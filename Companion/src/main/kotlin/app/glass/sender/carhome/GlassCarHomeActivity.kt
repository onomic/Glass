package app.glass.sender.carhome

import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.drawable.Drawable
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.glass.sender.data.SenderPreferences
import app.glass.sender.ui.components.CompanionIcons
import app.glass.sender.ui.theme.CompanionColors
import app.glass.sender.ui.theme.GlassSenderTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CarAppEntry(
    val packageName: String,
    val activityClassName: String,
    val label: String,
    val icon: ImageBitmap?,
)

/**
 * Native automotive Home Launcher displayed inside the Shizuku Car VirtualDisplay.
 *
 * - Blocks Back from closing Car Home so the virtual display never drops to an empty black void.
 * - Adapts cleanly between Full Screen (3 columns) and Split Panes (2 columns).
 * - Launches any tapped app directly onto the exact virtual displayId where this pane lives.
 */
class GlassCarHomeActivity : ComponentActivity() {

    private val localPinnedPackages = MutableStateFlow<List<String>>(emptyList())
    private val localHasCustomPins = MutableStateFlow(false)

    private val carHomeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                GlassCarDisplayService.ACTION_FINISH_CAR_HOME -> {
                    runCatching { finishAndRemoveTask() }
                }
                GlassCarDisplayService.ACTION_PINS_UPDATED -> {
                    val pins = intent.getStringArrayListExtra(GlassCarDisplayService.EXTRA_PINNED_PACKAGES)
                        ?.toList()
                        .orEmpty()
                    val custom = intent.getBooleanExtra(GlassCarDisplayService.EXTRA_HAS_CUSTOM_PINS, false)
                    localPinnedPackages.value = pins
                    localHasCustomPins.value = custom
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registerInstance(this)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        hideSystemBarsForCarDisplay()

        // Seed initial favorites directly from disk, then subscribe for live cross-process sync from main process.
        val initialPrefs = runCatching { SenderPreferences(this).settings.value }.getOrNull()
        if (initialPrefs != null) {
            localPinnedPackages.value = initialPrefs.pinnedPackages
            localHasCustomPins.value = initialPrefs.hasCustomizedPins
        }

        val filter = IntentFilter().apply {
            addAction(GlassCarDisplayService.ACTION_FINISH_CAR_HOME)
            addAction(GlassCarDisplayService.ACTION_PINS_UPDATED)
        }
        ContextCompat.registerReceiver(this, carHomeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        runCatching { startService(GlassCarDisplayService.createRequestPinsIntent(this)) }

        setContent {
            val savedPins by localPinnedPackages.collectAsState()
            val hasCustomizedPins by localHasCustomPins.collectAsState()
            var installedApps by remember { mutableStateOf<List<CarAppEntry>>(emptyList()) }
            var showAllApps by rememberSaveable { mutableStateOf(false) }
            var isSearchOpen by rememberSaveable { mutableStateOf(false) }
            var searchQuery by rememberSaveable { mutableStateOf("") }

            // Never let Back close Car Home onto an empty black virtual display!
            BackHandler(enabled = true) {
                when {
                    isSearchOpen -> {
                        searchQuery = ""
                        isSearchOpen = false
                    }
                    showAllApps -> showAllApps = false
                }
            }

            LaunchedEffect(Unit) {
                installedApps = withContext(Dispatchers.IO) {
                    loadLaunchableApps()
                }
            }

            val effectivePins = remember(installedApps, savedPins, hasCustomizedPins) {
                if (hasCustomizedPins) {
                    savedPins
                } else {
                    pickDefaultDrivingPins(installedApps)
                }
            }

            val pinnedApps = remember(installedApps, effectivePins) {
                val byPkg = installedApps.associateBy { it.packageName }
                val ordered = effectivePins.mapNotNull { byPkg[it] }
                ordered.ifEmpty { installedApps.take(9) }
            }

            GlassSenderTheme {
                GlassCarHomeScreen(
                    pinnedApps = pinnedApps,
                    allApps = installedApps,
                    pinnedPackageSet = effectivePins.toSet(),
                    showAllApps = showAllApps,
                    isSearchOpen = isSearchOpen,
                    searchQuery = searchQuery,
                    onToggleAllApps = { showAllApps = it },
                    onOpenSearch = { isSearchOpen = true },
                    onSearchQueryChange = { searchQuery = it },
                    onCloseSearch = {
                        searchQuery = ""
                        isSearchOpen = false
                    },
                    onOpenSettings = {
                        runCatching {
                            startService(
                                GlassCarDisplayService.createOpenSettingsIntent(this@GlassCarHomeActivity)
                            )
                        }
                    },
                    onLaunchApp = { entry ->
                        searchQuery = ""
                        isSearchOpen = false
                        launchAppOnThisDisplay(entry)
                    },
                    onTogglePin = { entry ->
                        val updated = if (entry.packageName in effectivePins) {
                            effectivePins.filterNot { it == entry.packageName }
                        } else {
                            effectivePins + entry.packageName
                        }
                        localPinnedPackages.value = updated
                        localHasCustomPins.value = true
                        runCatching {
                            startService(
                                GlassCarDisplayService.createTogglePinIntent(
                                    context = this@GlassCarHomeActivity,
                                    packageName = entry.packageName,
                                    effectivePins = effectivePins,
                                )
                            )
                        }
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        runCatching { startService(GlassCarDisplayService.createRequestPinsIntent(this)) }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(carHomeReceiver) }
        unregisterInstance(this)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBarsForCarDisplay()
        }
    }

    private fun hideSystemBarsForCarDisplay() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
    }

    private fun launchAppOnThisDisplay(entry: CarAppEntry) {
        val currentDisplayId = display?.displayId ?: 0
        val launchedViaService = runCatching {
            startService(
                GlassCarDisplayService.createLaunchFromHomeIntent(
                    context = this,
                    packageName = entry.packageName,
                    className = entry.activityClassName,
                    targetDisplayId = currentDisplayId,
                )
            ) != null
        }.getOrDefault(false)
        if (launchedViaService) return

        runCatching {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                component = ComponentName(entry.packageName, entry.activityClassName)
                addCategory(Intent.CATEGORY_LAUNCHER)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                )
            }
            val options = ActivityOptions.makeBasic().apply {
                if (currentDisplayId > 0) {
                    launchDisplayId = currentDisplayId
                }
            }
            startActivity(intent, options.toBundle())
        }
    }

    private fun loadLaunchableApps(): List<CarAppEntry> {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveList = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        return resolveList
            .mapNotNull { info ->
                val activityInfo = info.activityInfo ?: return@mapNotNull null
                val pkg = activityInfo.packageName ?: return@mapNotNull null
                if (pkg == packageName) return@mapNotNull null
                val label = info.loadLabel(pm).toString().trim().ifBlank { pkg }
                val iconBitmap = runCatching {
                    drawableToImageBitmap(info.loadIcon(pm), ICON_RENDER_PX)
                }.getOrNull()
                CarAppEntry(
                    packageName = pkg,
                    activityClassName = activityInfo.name,
                    label = label,
                    icon = iconBitmap,
                )
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase(Locale.getDefault()) }
    }

    private fun pickDefaultDrivingPins(allApps: List<CarAppEntry>): List<String> {
        val installedSet = allApps.map { it.packageName }.toSet()
        val matched = PREFERRED_DRIVING_PACKAGES.filter { it in installedSet }
        if (matched.size >= 6) return matched.take(9)
        val extra = allApps.map { it.packageName }.filterNot { it in matched }
        return (matched + extra).take(9)
    }

    private fun drawableToImageBitmap(drawable: Drawable, sizePx: Int): ImageBitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bmp.asImageBitmap()
    }

    companion object {
        private const val ICON_RENDER_PX = 128

        private val instanceLock = Any()
        private val activeInstances = mutableListOf<java.lang.ref.WeakReference<GlassCarHomeActivity>>()

        private fun registerInstance(activity: GlassCarHomeActivity) {
            val targetDisplayId = activity.display?.displayId ?: -1
            val stale = mutableListOf<GlassCarHomeActivity>()
            synchronized(instanceLock) {
                val iter = activeInstances.iterator()
                while (iter.hasNext()) {
                    val existing = iter.next().get()
                    if (existing == null || existing.isFinishing || existing.isDestroyed) {
                        iter.remove()
                    } else if (existing !== activity && targetDisplayId > 0 && existing.display?.displayId == targetDisplayId) {
                        stale.add(existing)
                        iter.remove()
                    }
                }
                activeInstances.add(java.lang.ref.WeakReference(activity))
            }
            stale.forEach { old ->
                runCatching { old.finishAndRemoveTask() }
            }
        }

        private fun unregisterInstance(activity: GlassCarHomeActivity) {
            synchronized(instanceLock) {
                activeInstances.removeAll { ref ->
                    val existing = ref.get()
                    existing == null || existing === activity
                }
            }
        }

        fun finishAllInstances() {
            val snapshot = synchronized(instanceLock) {
                val list = activeInstances.mapNotNull { it.get() }
                activeInstances.clear()
                list
            }
            if (snapshot.isEmpty()) return
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                snapshot.forEach { act ->
                    runCatching { act.finishAndRemoveTask() }
                }
            }
        }

        private val PREFERRED_DRIVING_PACKAGES = listOf(
            "com.google.android.apps.maps",
            "com.waze",
            "com.spotify.music",
            "com.google.android.apps.youtube.music",
            "com.google.android.youtube",
            "com.apple.android.music",
            "com.audible.application",
            "com.google.android.dialer",
            "com.oneplus.dialer",
            "com.google.android.apps.messaging",
            "com.android.chrome",
            "com.android.settings",
        )
    }
}

@Composable
private fun GlassCarHomeScreen(
    pinnedApps: List<CarAppEntry>,
    allApps: List<CarAppEntry>,
    pinnedPackageSet: Set<String>,
    showAllApps: Boolean,
    isSearchOpen: Boolean,
    searchQuery: String,
    onToggleAllApps: (Boolean) -> Unit,
    onOpenSearch: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onCloseSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onLaunchApp: (CarAppEntry) -> Unit,
    onTogglePin: (CarAppEntry) -> Unit,
) {
    var timeText by remember { mutableStateOf(formatTime()) }
    var dateText by remember { mutableStateOf(formatDate()) }
    val searchFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        while (true) {
            timeText = formatTime()
            dateText = formatDate()
            delay(15_000L)
        }
    }

    LaunchedEffect(isSearchOpen) {
        if (isSearchOpen) {
            delay(80L)
            runCatching { searchFocusRequester.requestFocus() }
            keyboardController?.show()
        } else {
            keyboardController?.hide()
        }
    }

    val trimmedQuery = searchQuery.trim()
    val displayedApps = remember(isSearchOpen, trimmedQuery, showAllApps, allApps, pinnedApps) {
        if (isSearchOpen) {
            filterAndRankApps(allApps, trimmedQuery)
        } else if (showAllApps) {
            allApps
        } else {
            pinnedApps
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(CompanionColors.Canvas),
    ) {
        val isCompactPane = maxWidth < 410.dp
        val showSettingsLabel = maxWidth >= 520.dp
        val isShortStackedPane = maxHeight < 420.dp && maxWidth >= 460.dp
        val columns = when {
            isCompactPane -> 2
            isShortStackedPane -> 4
            else -> 3
        }
        val hPad = if (isCompactPane) 14.dp else 20.dp
        val vPad = if (isShortStackedPane) 12.dp else 18.dp

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            CompanionColors.Accent.copy(alpha = 0.14f),
                            CompanionColors.Canvas.copy(alpha = 0f),
                        ),
                        radius = 740f,
                    )
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = hPad, vertical = vPad),
        ) {
            AnimatedContent(
                targetState = isSearchOpen,
                transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
                label = "car_home_header",
            ) { searching ->
                if (!searching) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column {
                            Text(
                                text = timeText,
                                style = MaterialTheme.typography.displaySmall.copy(
                                    fontSize = if (isCompactPane) 28.sp else 36.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                    letterSpacing = (-1.0).sp,
                                ),
                                color = CompanionColors.TextPrimary,
                            )
                            Text(
                                text = dateText,
                                style = if (isCompactPane) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                                color = CompanionColors.TextSecondary,
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(if (isCompactPane) 6.dp else 8.dp),
                        ) {
                            // Calm frosted Magnifying Glass button — 1 tap to search all installed apps
                            Surface(
                                modifier = Modifier.size(if (isCompactPane) 40.dp else 44.dp),
                                shape = CircleShape,
                                color = CompanionColors.CardTop.copy(alpha = 0.92f),
                                border = BorderStroke(1.dp, CompanionColors.Hairline),
                                onClick = onOpenSearch,
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = CompanionIcons.Search,
                                        contentDescription = "Search apps",
                                        tint = CompanionColors.TextPrimary,
                                        modifier = Modifier.size(if (isCompactPane) 18.dp else 20.dp),
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(CompanionColors.CardTop.copy(alpha = 0.9f))
                                    .border(1.dp, CompanionColors.Hairline, CircleShape)
                                    .padding(3.dp),
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                CarHomeTabPill(
                                    label = "Drive",
                                    compact = isCompactPane,
                                    selected = !showAllApps,
                                    onClick = { onToggleAllApps(false) },
                                )
                                CarHomeTabPill(
                                    label = if (isCompactPane) "All" else "All Apps",
                                    compact = isCompactPane,
                                    selected = showAllApps,
                                    onClick = { onToggleAllApps(true) },
                                )
                            }

                            // Car Receiver Settings — cleanly integrated into Home Apps header
                            Surface(
                                modifier = if (showSettingsLabel) {
                                    Modifier.height(44.dp)
                                } else {
                                    Modifier.size(if (isCompactPane) 40.dp else 44.dp)
                                },
                                shape = CircleShape,
                                color = CompanionColors.CardTop.copy(alpha = 0.92f),
                                border = BorderStroke(1.dp, CompanionColors.Hairline),
                                onClick = onOpenSettings,
                            ) {
                                if (showSettingsLabel) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                                    ) {
                                        Icon(
                                            imageVector = CompanionIcons.Settings,
                                            contentDescription = "Car Display Settings",
                                            tint = CompanionColors.TextPrimary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Text(
                                            text = "Settings",
                                            style = MaterialTheme.typography.labelLarge.copy(
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = CompanionColors.TextPrimary,
                                            maxLines = 1,
                                        )
                                    }
                                } else {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = CompanionIcons.Settings,
                                            contentDescription = "Car Display Settings",
                                            tint = CompanionColors.TextPrimary,
                                            modifier = Modifier.size(if (isCompactPane) 18.dp else 20.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // Clean, generous automotive search bar with instant clear/exit
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp),
                        shape = RoundedCornerShape(18.dp),
                        color = CompanionColors.CardTop,
                        border = BorderStroke(1.5.dp, CompanionColors.Accent.copy(alpha = 0.72f)),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(start = 16.dp, end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = CompanionIcons.Search,
                                contentDescription = null,
                                tint = CompanionColors.Accent,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                            Box(
                                modifier = Modifier.weight(1f),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        text = "Search all apps…",
                                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp),
                                        color = CompanionColors.TextTertiary,
                                        maxLines = 1,
                                    )
                                }
                                BasicTextField(
                                    value = searchQuery,
                                    onValueChange = onSearchQueryChange,
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.titleMedium.copy(
                                        fontSize = 16.sp,
                                        color = CompanionColors.TextPrimary,
                                    ),
                                    cursorBrush = SolidColor(CompanionColors.Accent),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(
                                        onSearch = {
                                            if (displayedApps.size == 1) {
                                                keyboardController?.hide()
                                                onLaunchApp(displayedApps.first())
                                            } else {
                                                keyboardController?.hide()
                                            }
                                        },
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(searchFocusRequester),
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Surface(
                                modifier = Modifier.size(38.dp),
                                shape = CircleShape,
                                color = Color.White.copy(alpha = 0.08f),
                                onClick = {
                                    if (searchQuery.isNotEmpty()) {
                                        onSearchQueryChange("")
                                    } else {
                                        keyboardController?.hide()
                                        onCloseSearch()
                                    }
                                },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = CompanionIcons.Close,
                                        contentDescription = if (searchQuery.isNotEmpty()) "Clear search" else "Close search",
                                        tint = CompanionColors.TextPrimary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val sectionLabel = when {
                    isSearchOpen && trimmedQuery.isNotEmpty() ->
                        if (displayedApps.size == 1) "1 MATCH" else "${displayedApps.size} MATCHES"
                    isSearchOpen -> "ALL APPS (${allApps.size})"
                    showAllApps -> "ALL APPS (${allApps.size})"
                    else -> "FAVORITES"
                }
                Text(
                    text = sectionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isSearchOpen && trimmedQuery.isNotEmpty()) CompanionColors.Accent else CompanionColors.TextTertiary,
                )
                if (!isCompactPane) {
                    Text(
                        text = when {
                            isSearchOpen -> "Tap to open · Hold to pin"
                            showAllApps -> "Hold any app to pin"
                            else -> "Hold to unpin"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = CompanionColors.TextTertiary,
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            if (isSearchOpen && displayedApps.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = CompanionIcons.Search,
                            contentDescription = null,
                            tint = CompanionColors.TextTertiary,
                            modifier = Modifier.size(34.dp),
                        )
                        Text(
                            text = "No apps matching \"$trimmedQuery\"",
                            style = MaterialTheme.typography.titleMedium,
                            color = CompanionColors.TextSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columns),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(if (isCompactPane) 10.dp else 14.dp),
                    verticalArrangement = Arrangement.spacedBy(if (isCompactPane) 10.dp else 14.dp),
                ) {
                    items(
                        items = displayedApps,
                        key = { it.packageName },
                    ) { app ->
                        CarAppTile(
                            app = app,
                            compact = isCompactPane,
                            isPinned = app.packageName in pinnedPackageSet,
                            showPinBadge = showAllApps || isSearchOpen,
                            onClick = {
                                keyboardController?.hide()
                                onLaunchApp(app)
                            },
                            onLongClick = { onTogglePin(app) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CarHomeTabPill(
    label: String,
    compact: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = CircleShape,
        color = if (selected) CompanionColors.AccentSoft else Color.Transparent,
        border = if (selected) BorderStroke(1.dp, CompanionColors.Accent.copy(alpha = 0.55f)) else null,
        onClick = onClick,
    ) {
        Text(
            text = label,
            style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
            color = if (selected) CompanionColors.TextPrimary else CompanionColors.TextSecondary,
            modifier = Modifier.padding(
                horizontal = if (compact) 12.dp else 16.dp,
                vertical = if (compact) 8.dp else 10.dp,
            ),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CarAppTile(
    app: CarAppEntry,
    compact: Boolean,
    isPinned: Boolean,
    showPinBadge: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "tile_scale",
    )

    Box(
        modifier = Modifier
            .scale(scale)
            .fillMaxWidth()
            .aspectRatio(0.95f)
            .clip(RoundedCornerShape(if (compact) 20.dp else 24.dp))
            .background(
                Brush.verticalGradient(
                    colors = listOf(CompanionColors.CardTop, CompanionColors.CardBottom),
                )
            )
            .border(
                width = 1.dp,
                color = if (showPinBadge && isPinned) {
                    CompanionColors.Accent.copy(alpha = 0.45f)
                } else {
                    CompanionColors.Hairline
                },
                shape = RoundedCornerShape(if (compact) 20.dp else 24.dp),
            )
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(if (compact) 10.dp else 12.dp),
    ) {
        if (showPinBadge && isPinned) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(CompanionColors.Accent),
            )
        }

        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            val iconSize = if (compact) 50.dp else 58.dp
            if (app.icon != null) {
                Image(
                    bitmap = app.icon,
                    contentDescription = app.label,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .size(iconSize)
                        .clip(RoundedCornerShape(14.dp)),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(iconSize)
                        .clip(RoundedCornerShape(14.dp))
                        .background(CompanionColors.AccentSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = CompanionIcons.DirectionsCar,
                        contentDescription = null,
                        tint = CompanionColors.Accent,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            Text(
                text = app.label,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = if (compact) 13.sp else 14.sp),
                color = CompanionColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private fun filterAndRankApps(allApps: List<CarAppEntry>, rawQuery: String): List<CarAppEntry> {
    val q = rawQuery.trim().lowercase(Locale.getDefault())
    if (q.isEmpty()) return allApps
    return allApps
        .mapNotNull { entry ->
            val labelLower = entry.label.lowercase(Locale.getDefault())
            val rank = when {
                labelLower == q -> 0
                labelLower.startsWith(q) -> 1
                labelLower.split(' ', '-', '_').any { it.startsWith(q) } -> 2
                labelLower.contains(q) -> 3
                entry.packageName.lowercase(Locale.getDefault()).contains(q) -> 4
                else -> return@mapNotNull null
            }
            rank to entry
        }
        .sortedWith(compareBy<Pair<Int, CarAppEntry>> { it.first }.thenBy { it.second.label.lowercase(Locale.getDefault()) })
        .map { it.second }
}

private fun formatTime(): String =
    SimpleDateFormat("h:mm", Locale.getDefault()).format(Date())

private fun formatDate(): String =
    SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date())
