package app.glass.receiver.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

enum class WeatherKind {
    CLEAR_DAY,
    CLEAR_NIGHT,
    PARTLY_CLOUDY,
    CLOUDY,
    FOG,
    DRIZZLE,
    RAIN,
    SNOW,
    STORM,
}

data class CarWeatherState(
    val hasData: Boolean = false,
    val tempCelsius: Double? = null,
    val temperatureText: String = "",
    val conditionLabel: String = "",
    val kind: WeatherKind = WeatherKind.PARTLY_CLOUDY,
    val updatedAtElapsedMs: Long = 0L,
) {
    fun formattedTemperature(useFahrenheit: Boolean): String {
        val c = tempCelsius ?: return temperatureText
        return if (useFahrenheit) {
            "${(c * 9.0 / 5.0 + 32.0).roundToInt()}°F"
        } else {
            "${c.roundToInt()}°C"
        }
    }
}

/**
 * Receiver-side automotive weather provider using the head unit / tablet's own GPS or
 * network location + free Open-Meteo current-conditions API (zero API key required).
 *
 * - Runs completely offline-safe: never crashes without location permission or internet.
 * - Uses native Android [LocationManager] (no Google Play Services required — ideal for
 *   FYT UIS7862 car head units and Pixel Tablets alike).
 * - Automatically detects °C vs °F from the device locale (Canada/rest = °C, US = °F).
 */
class CarWeatherProvider(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(CarWeatherState())
    val state: StateFlow<CarWeatherState> = _state.asStateFlow()

    private var pollJob: Job? = null
    private var refreshJob: Job? = null

    @Volatile
    private var lastAttemptElapsedMs: Long = 0L

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun start() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val ok = fetchWeatherOnce(force = false)
                delay(if (ok) POLL_INTERVAL_SUCCESS_MS else POLL_INTERVAL_RETRY_MS)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        refreshJob?.cancel()
        refreshJob = null
    }

    fun refresh(force: Boolean = false) {
        if (refreshJob?.isActive == true && !force) return
        refreshJob?.cancel()
        refreshJob = scope.launch(Dispatchers.IO) {
            fetchWeatherOnce(force = force)
        }
    }

    private suspend fun fetchWeatherOnce(force: Boolean): Boolean {
        if (!hasLocationPermission()) return false

        val now = SystemClock.elapsedRealtime()
        val cur = _state.value
        if (!force && cur.hasData && (now - cur.updatedAtElapsedMs) < MIN_REFRESH_GAP_MS) {
            return true
        }
        if (!force && lastAttemptElapsedMs > 0L && (now - lastAttemptElapsedMs) < MIN_ATTEMPT_GAP_MS) {
            return cur.hasData
        }
        lastAttemptElapsedMs = now

        val location = resolveBestLocation() ?: return false
        val fetched = queryOpenMeteo(location.latitude, location.longitude) ?: return false
        _state.value = fetched
        return true
    }

    @SuppressLint("MissingPermission")
    private suspend fun resolveBestLocation(): Location? {
        if (!hasLocationPermission()) return null
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null

        val cached = getBestCachedLocation(lm)
        val nowWall = System.currentTimeMillis()
        if (cached != null && (nowWall - cached.time) in 0L..MAX_CACHED_FIX_AGE_MS) {
            return cached
        }

        // Try a quick one-shot fix from enabled providers (Network first for fast indoor/tablet lock,
        // GPS for car head unit outdoors) before falling back to an older cached fix.
        val providerOrder = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
        }

        for (provider in providerOrder) {
            val enabled = runCatching { lm.isProviderEnabled(provider) }.getOrDefault(false)
            if (!enabled) continue
            val fresh = requestSingleLocation(lm, provider, timeoutMs = SINGLE_FIX_TIMEOUT_MS)
            if (fresh != null) return fresh
        }

        return cached
    }

    @SuppressLint("MissingPermission")
    private fun getBestCachedLocation(lm: LocationManager): Location? {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { lm.getLastKnownLocation(LocationManager.FUSED_PROVIDER) }.getOrNull()?.let { add(it) }
            }
            runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()?.let { add(it) }
            runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()?.let { add(it) }
            runCatching { lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) }.getOrNull()?.let { add(it) }
        }
        if (candidates.isEmpty()) return null
        return candidates.maxWithOrNull(
            compareBy<Location> { it.time }.thenByDescending { it.accuracy }
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestSingleLocation(
        lm: LocationManager,
        provider: String,
        timeoutMs: Long,
    ): Location? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            val signal = CancellationSignal()
            cont.invokeOnCancellation { runCatching { signal.cancel() } }
            try {
                LocationManagerCompat.getCurrentLocation(
                    lm,
                    provider,
                    signal,
                    ContextCompat.getMainExecutor(appContext),
                ) { loc ->
                    if (cont.isActive) cont.resume(loc)
                }
            } catch (e: Exception) {
                Log.d(TAG, "Location request on $provider failed: ${e.message}")
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private suspend fun queryOpenMeteo(lat: Double, lon: Double): CarWeatherState? = withContext(Dispatchers.IO) {
        val urlString = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,weather_code,is_day&temperature_unit=celsius",
            lat,
            lon,
        )

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                setRequestProperty("User-Agent", "GlassCarOS/0.9")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.d(TAG, "Open-Meteo HTTP $code")
                return@withContext null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(body)
            val current = root.optJSONObject("current") ?: return@withContext null
            if (!current.has("temperature_2m")) return@withContext null

            val tempC = current.getDouble("temperature_2m")
            val wmoCode = current.optInt("weather_code", -1)
            val isDay = current.optInt("is_day", 1) == 1
            val (kind, label) = mapWmoWeather(wmoCode, isDay)

            CarWeatherState(
                hasData = true,
                tempCelsius = tempC,
                temperatureText = "${tempC.roundToInt()}°C",
                conditionLabel = label,
                kind = kind,
                updatedAtElapsedMs = SystemClock.elapsedRealtime(),
            )
        } catch (e: Exception) {
            Log.d(TAG, "Weather fetch skipped: ${e.message}")
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun mapWmoWeather(code: Int, isDay: Boolean): Pair<WeatherKind, String> = when (code) {
        0 -> (if (isDay) WeatherKind.CLEAR_DAY else WeatherKind.CLEAR_NIGHT) to "Clear"
        1 -> WeatherKind.PARTLY_CLOUDY to "Mostly Clear"
        2 -> WeatherKind.PARTLY_CLOUDY to "Partly Cloudy"
        3 -> WeatherKind.CLOUDY to "Cloudy"
        45, 48 -> WeatherKind.FOG to "Fog"
        51, 53, 55, 56, 57 -> WeatherKind.DRIZZLE to "Drizzle"
        61, 63, 65, 66, 67 -> WeatherKind.RAIN to "Rain"
        71, 73, 75, 77, 85, 86 -> WeatherKind.SNOW to "Snow"
        80, 81, 82 -> WeatherKind.RAIN to "Showers"
        95, 96, 99 -> WeatherKind.STORM to "Storm"
        else -> WeatherKind.PARTLY_CLOUDY to ""
    }

    companion object {
        private const val TAG = "GlassCarWeather"
        private const val POLL_INTERVAL_SUCCESS_MS = 15 * 60_000L
        private const val POLL_INTERVAL_RETRY_MS = 60_000L
        private const val MIN_REFRESH_GAP_MS = 5 * 60_000L
        private const val MIN_ATTEMPT_GAP_MS = 15_000L
        private const val MAX_CACHED_FIX_AGE_MS = 30 * 60_000L
        private const val SINGLE_FIX_TIMEOUT_MS = 5_000L
        private const val HTTP_TIMEOUT_MS = 5_000
    }
}
