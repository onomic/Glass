package app.glass.sender.carhome

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.drawable.Drawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.glass.sender.GlassSenderApplication
import app.glass.sender.ui.components.CompanionIcons
import app.glass.sender.ui.theme.CompanionColors
import app.glass.sender.ui.theme.GlassSenderTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
 * Native 768x820 automotive Home Launcher displayed inside the Shizuku Car VirtualDisplay.
 *
 * Designed with flagship automotive ergonomics: obsidian OLED canvas, crisp tabular clock,
 * large glass-framed app tiles, smart default driving favorites, long-press pin/unpin,
 * and an instant All Apps drawer that launches any installed app directly onto the car display.
 */
class GlassCarHomeActivity : ComponentActivity() {

    private val hostManager by lazy {
        (application as GlassSenderApplication).hostManager
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        hideSystemBarsForCarDisplay()

        setContent {
            val settings by hostManager.preferences.settings.collectAsState()
            var installedApps by remember { mutableStateOf<List<CarAppEntry>>(emptyList()) }
            var showAllApps by rememberSaveable { mutableStateOf(false) }

            LaunchedEffect(Unit) {
                installedApps = withContext(Dispatchers.IO) {
                    loadLaunchableApps()
                }
            }

            val effectivePins = remember(installedApps, settings.pinnedPackages, settings.hasCustomizedPins) {
                if (settings.hasCustomizedPins) {
                    settings.pinnedPackages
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
                    onToggleAllApps = { showAllApps = it },
                    onLaunchApp = { entry -> launchAppOnThisDisplay(entry) },
                    onTogglePin = { entry ->
                        hostManager.preferences.togglePinnedPackage(entry.packageName, effectivePins)
                    },
                )
            }
        }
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
        val launchedViaShell = hostManager.launchAppOnCarDisplay(
            packageName = entry.packageName,
            className = entry.activityClassName,
        )
        if (launchedViaShell) return

        // Direct ActivityOptions fallback targeting this Activity's current displayId.
        val currentDisplayId = display?.displayId ?: 0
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
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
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

        private val PREFERRED_DRIVING_PACKAGES = listOf(
            "com.google.android.apps.maps",       // Google Maps
            "com.waze",                           // Waze
            "com.spotify.music",                  // Spotify
            "com.google.android.apps.youtube.music", // YouTube Music
            "com.google.android.youtube",         // YouTube
            "com.apple.android.music",            // Apple Music
            "com.audible.application",            // Audible
            "com.google.android.dialer",          // Phone
            "com.oneplus.dialer",                 // OnePlus Phone
            "com.google.android.apps.messaging",  // Google Messages
            "com.android.chrome",                 // Chrome
            "com.android.settings",               // Settings
        )
    }
}

@Composable
private fun GlassCarHomeScreen(
    pinnedApps: List<CarAppEntry>,
    allApps: List<CarAppEntry>,
    pinnedPackageSet: Set<String>,
    showAllApps: Boolean,
    onToggleAllApps: (Boolean) -> Unit,
    onLaunchApp: (CarAppEntry) -> Unit,
    onTogglePin: (CarAppEntry) -> Unit,
) {
    var timeText by remember { mutableStateOf(formatTime()) }
    var dateText by remember { mutableStateOf(formatDate()) }

    LaunchedEffect(Unit) {
        while (true) {
            timeText = formatTime()
            dateText = formatDate()
            delay(15_000L)
        }
    }

    val displayedApps = if (showAllApps) allApps else pinnedApps

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CompanionColors.Canvas),
    ) {
        // Subtle horizon illumination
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
                .padding(horizontal = 22.dp, vertical = 20.dp),
        ) {
            // Cockpit Clock + Mode Pill Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.displaySmall.copy(
                            fontSize = 36.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                            letterSpacing = (-1.0).sp,
                        ),
                        color = CompanionColors.TextPrimary,
                    )
                    Text(
                        text = dateText,
                        style = MaterialTheme.typography.bodyLarge,
                        color = CompanionColors.TextSecondary,
                    )
                }

                // Segmented Favorites / All Apps pill
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(CompanionColors.CardTop.copy(alpha = 0.9f))
                        .border(1.dp, CompanionColors.Hairline, CircleShape)
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CarHomeTabPill(
                        label = "Drive",
                        selected = !showAllApps,
                        onClick = { onToggleAllApps(false) },
                    )
                    CarHomeTabPill(
                        label = "All Apps",
                        selected = showAllApps,
                        onClick = { onToggleAllApps(true) },
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (showAllApps) "ALL APPS (${allApps.size})" else "FAVORITES",
                    style = MaterialTheme.typography.labelMedium,
                    color = CompanionColors.TextTertiary,
                )
                Text(
                    text = if (showAllApps) "Hold any app to pin" else "Hold to unpin",
                    style = MaterialTheme.typography.labelMedium,
                    color = CompanionColors.TextTertiary,
                )
            }

            Spacer(Modifier.height(14.dp))

            // 3-column automotive app tile grid
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                items(
                    items = displayedApps,
                    key = { it.packageName },
                ) { app ->
                    CarAppTile(
                        app = app,
                        isPinned = app.packageName in pinnedPackageSet,
                        showPinBadge = showAllApps,
                        onClick = { onLaunchApp(app) },
                        onLongClick = { onTogglePin(app) },
                    )
                }
            }
        }
    }
}

@Composable
private fun CarHomeTabPill(
    label: String,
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
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) CompanionColors.TextPrimary else CompanionColors.TextSecondary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CarAppTile(
    app: CarAppEntry,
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
            .clip(RoundedCornerShape(24.dp))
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
                shape = RoundedCornerShape(24.dp),
            )
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(12.dp),
    ) {
        if (showPinBadge && isPinned) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(CompanionColors.Accent),
            )
        }

        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (app.icon != null) {
                Image(
                    bitmap = app.icon,
                    contentDescription = app.label,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .size(58.dp)
                        .clip(RoundedCornerShape(16.dp)),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(58.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(CompanionColors.AccentSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = CompanionIcons.DirectionsCar,
                        contentDescription = null,
                        tint = CompanionColors.Accent,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            Text(
                text = app.label,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp),
                color = CompanionColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private fun formatTime(): String =
    SimpleDateFormat("h:mm", Locale.getDefault()).format(Date())

private fun formatDate(): String =
    SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date())
