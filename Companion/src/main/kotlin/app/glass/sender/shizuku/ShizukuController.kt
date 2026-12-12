package app.glass.sender.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import app.glass.sender.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

enum class ShizukuStatus(val label: String) {
    NOT_INSTALLED("Install Shizuku for native 768×820 mode"),
    NOT_RUNNING("Open Shizuku & start via Wireless Debugging"),
    PERMISSION_REQUIRED("Tap to grant Shizuku display permission"),
    READY("Shizuku active · Ready for native 768×820"),
    BOUND("Car Display engine connected"),
}

/**
 * Manages Shizuku binder availability, permission grants, and binding to [GlassShellDisplayService].
 */
class ShizukuController(context: Context) {

    private val appContext = context.applicationContext
    private val bindMutex = Mutex()

    private val _status = MutableStateFlow(ShizukuStatus.NOT_RUNNING)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    @Volatile
    private var boundService: IGlassShellService? = null

    @Volatile
    private var pendingBind: CompletableDeferred<IGlassShellService?>? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, GlassShellDisplayService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("glass_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = service?.let { IGlassShellService.Stub.asInterface(it) }
            boundService = stub
            Log.i(TAG, "Shizuku UserService connected (valid=${stub != null})")
            pendingBind?.complete(stub)
            pendingBind = null
            refreshStatus()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.i(TAG, "Shizuku UserService disconnected")
            boundService = null
            pendingBind?.complete(null)
            pendingBind = null
            refreshStatus()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        boundService = null
        pendingBind?.complete(null)
        pendingBind = null
        refreshStatus()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            refreshStatus()
        }
    }

    init {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        refreshStatus()
    }

    fun refreshStatus(): ShizukuStatus {
        val next = when {
            boundService?.asBinder()?.isBinderAlive == true -> ShizukuStatus.BOUND
            !isShizukuAppInstalled() && !Shizuku.pingBinder() -> ShizukuStatus.NOT_INSTALLED
            !Shizuku.pingBinder() -> ShizukuStatus.NOT_RUNNING
            Shizuku.isPreV11() -> ShizukuStatus.NOT_RUNNING
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED ->
                ShizukuStatus.PERMISSION_REQUIRED
            else -> ShizukuStatus.READY
        }
        _status.value = next
        return next
    }

    fun isReadyOrBound(): Boolean {
        val s = refreshStatus()
        return s == ShizukuStatus.READY || s == ShizukuStatus.BOUND
    }

    fun requestPermission() {
        val s = refreshStatus()
        if (s == ShizukuStatus.PERMISSION_REQUIRED && !Shizuku.isPreV11()) {
            runCatching {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            }.onFailure {
                Log.w(TAG, "Shizuku.requestPermission failed: ${it.message}")
            }
        }
    }

    fun currentService(): IGlassShellService? =
        boundService?.takeIf { it.asBinder().isBinderAlive }

    suspend fun ensureBound(): IGlassShellService? = bindMutex.withLock {
        currentService()?.let { return it }
        if (!isReadyOrBound()) return null

        val deferred = CompletableDeferred<IGlassShellService?>()
        pendingBind = deferred
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (e: Exception) {
            Log.e(TAG, "Shizuku.bindUserService failed: ${e.message}", e)
            pendingBind = null
            return null
        }

        return withTimeoutOrNull(BIND_TIMEOUT_MS) {
            deferred.await()
        }.also { result ->
            if (result == null) {
                pendingBind = null
            }
        }
    }

    fun unbind() {
        val svc = boundService
        boundService = null
        runCatching { svc?.releaseAllDisplays() }
        runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
        refreshStatus()
    }

    private fun isShizukuAppInstalled(): Boolean {
        return runCatching {
            appContext.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "GlassShizukuCtrl"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 5271
        private const val BIND_TIMEOUT_MS = 5_000L
    }
}
