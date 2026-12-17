package app.glass.receiver.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight, unified automotive icon set (consistent 2dp rounded-stroke geometry).
 * Replaces material-icons-extended (~45 MB debug DEX bloat) with <10 KB of crisp vectors.
 */
object GlassIcons {

    val Settings: ImageVector by lazy {
        strokeIcon("Settings") {
            // Center ring
            moveTo(12f, 8.75f)
            arcTo(3.25f, 3.25f, 0f, true, false, 12f, 15.25f)
            arcTo(3.25f, 3.25f, 0f, true, false, 12f, 8.75f)
            close()
            // Outer gear silhouette
            moveTo(19.4f, 15f)
            lineTo(20.9f, 13.7f)
            lineTo(20.9f, 10.3f)
            lineTo(19.4f, 9f)
            lineTo(18.6f, 7.2f)
            lineTo(19.2f, 5.3f)
            lineTo(16.8f, 3.4f)
            lineTo(15.1f, 4.4f)
            lineTo(13.2f, 3.8f)
            lineTo(12f, 2.2f)
            lineTo(8.8f, 3.8f)
            lineTo(7.2f, 4.4f)
            lineTo(5.3f, 3.8f)
            lineTo(3.4f, 6.2f)
            lineTo(4.4f, 7.9f)
            lineTo(3.8f, 9.8f)
            lineTo(2.2f, 11f)
            lineTo(3.1f, 14.3f)
            lineTo(4.6f, 15.6f)
            lineTo(5.4f, 17.4f)
            lineTo(4.8f, 19.3f)
            lineTo(7.2f, 21.2f)
            lineTo(8.9f, 20.2f)
            lineTo(10.8f, 20.8f)
            lineTo(12f, 22f)
            lineTo(15.2f, 20.4f)
            lineTo(16.8f, 19.8f)
            lineTo(18.7f, 20.4f)
            lineTo(20.6f, 18f)
            lineTo(19.6f, 16.3f)
            close()
        }
    }

    val Phonelink: ImageVector by lazy {
        strokeIcon("Phonelink") {
            // Car screen frame
            moveTo(3f, 6.5f)
            arcTo(2f, 2f, 0f, false, true, 5f, 4.5f)
            lineTo(17f, 4.5f)
            arcTo(2f, 2f, 0f, false, true, 19f, 6.5f)
            lineTo(19f, 8.5f)
            moveTo(3f, 6.5f)
            lineTo(3f, 16.5f)
            arcTo(2f, 2f, 0f, false, false, 5f, 18.5f)
            lineTo(11f, 18.5f)
            // Phone frame overlapping bottom-right
            moveTo(14.5f, 10.5f)
            lineTo(19.5f, 10.5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 21f, 12f)
            lineTo(21f, 19f)
            arcTo(1.5f, 1.5f, 0f, false, true, 19.5f, 20.5f)
            lineTo(14.5f, 20.5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 13f, 19f)
            lineTo(13f, 12f)
            arcTo(1.5f, 1.5f, 0f, false, true, 14.5f, 10.5f)
            close()
        }
    }

    val PlayArrow: ImageVector by lazy {
        fillIcon("PlayArrow") {
            moveTo(8f, 6.82f)
            verticalLineTo(17.18f)
            curveTo(8f, 17.97f, 8.87f, 18.45f, 9.54f, 18.02f)
            lineTo(17.68f, 12.84f)
            curveTo(18.3f, 12.45f, 18.3f, 11.55f, 17.68f, 11.15f)
            lineTo(9.54f, 5.98f)
            curveTo(8.87f, 5.55f, 8f, 6.03f, 8f, 6.82f)
            close()
        }
    }

    val Close: ImageVector by lazy {
        strokeIcon("Close") {
            moveTo(6f, 6f)
            lineTo(18f, 18f)
            moveTo(18f, 6f)
            lineTo(6f, 18f)
        }
    }

    val Bolt: ImageVector by lazy {
        strokeIcon("Bolt") {
            moveTo(13.2f, 2.5f)
            lineTo(5.5f, 13.2f)
            lineTo(11.6f, 13.2f)
            lineTo(10.8f, 21.5f)
            lineTo(18.5f, 10.8f)
            lineTo(12.4f, 10.8f)
            close()
        }
    }

    val HighQuality: ImageVector by lazy {
        strokeIcon("HighQuality") {
            // Sliders / tuning controls
            moveTo(4f, 7f)
            lineTo(14f, 7f)
            moveTo(18f, 7f)
            lineTo(20f, 7f)
            moveTo(16f, 5f)
            arcTo(2f, 2f, 0f, true, false, 16f, 9f)
            arcTo(2f, 2f, 0f, true, false, 16f, 5f)
            moveTo(4f, 17f)
            lineTo(8f, 17f)
            moveTo(12f, 17f)
            lineTo(20f, 17f)
            moveTo(10f, 15f)
            arcTo(2f, 2f, 0f, true, false, 10f, 19f)
            arcTo(2f, 2f, 0f, true, false, 10f, 15f)
        }
    }

    val WifiTethering: ImageVector by lazy {
        strokeIcon("WifiTethering") {
            // Center dot
            moveTo(12f, 12.2f)
            arcTo(1.2f, 1.2f, 0f, true, false, 12f, 14.6f)
            arcTo(1.2f, 1.2f, 0f, true, false, 12f, 12.2f)
            // Inner wave
            moveTo(8.6f, 16.8f)
            arcTo(4.8f, 4.8f, 0f, true, true, 15.4f, 16.8f)
            // Outer wave
            moveTo(5.6f, 19.6f)
            arcTo(8.8f, 8.8f, 0f, true, true, 18.4f, 19.6f)
        }
    }

    val Smartphone: ImageVector by lazy {
        strokeIcon("Smartphone") {
            moveTo(7.5f, 3f)
            lineTo(16.5f, 3f)
            arcTo(2f, 2f, 0f, false, true, 18.5f, 5f)
            lineTo(18.5f, 19f)
            arcTo(2f, 2f, 0f, false, true, 16.5f, 21f)
            lineTo(7.5f, 21f)
            arcTo(2f, 2f, 0f, false, true, 5.5f, 19f)
            lineTo(5.5f, 5f)
            arcTo(2f, 2f, 0f, false, true, 7.5f, 3f)
            close()
            moveTo(10.5f, 17.8f)
            lineTo(13.5f, 17.8f)
        }
    }

    val CheckCircle: ImageVector by lazy {
        strokeIcon("CheckCircle") {
            moveTo(12f, 2.5f)
            arcTo(9.5f, 9.5f, 0f, true, false, 12f, 21.5f)
            arcTo(9.5f, 9.5f, 0f, true, false, 12f, 2.5f)
            moveTo(8.2f, 12.3f)
            lineTo(10.8f, 14.9f)
            lineTo(16.2f, 9.3f)
        }
    }

    val TouchApp: ImageVector by lazy {
        strokeIcon("TouchApp") {
            // Ripple arc
            moveTo(7.5f, 9.2f)
            arcTo(4.8f, 4.8f, 0f, true, true, 16.5f, 9.2f)
            // Finger tap silhouette
            moveTo(12f, 7.5f)
            lineTo(12f, 15.5f)
            moveTo(12f, 11.5f)
            lineTo(16.2f, 13f)
            arcTo(2f, 2f, 0f, false, true, 17.5f, 15.4f)
            lineTo(16.5f, 19.5f)
            arcTo(2f, 2f, 0f, false, true, 14.6f, 21f)
            lineTo(9.8f, 21f)
            arcTo(2f, 2f, 0f, false, true, 8.1f, 19.9f)
            lineTo(6.2f, 16.2f)
            arcTo(1.4f, 1.4f, 0f, false, true, 8.3f, 14.5f)
            lineTo(10f, 15.5f)
            lineTo(10f, 8.5f)
            arcTo(1f, 1f, 0f, false, true, 12f, 7.5f)
        }
    }

    val ArrowBack: ImageVector by lazy {
        strokeIcon("ArrowBack") {
            moveTo(19f, 12f)
            lineTo(5.5f, 12f)
            moveTo(11.5f, 6f)
            lineTo(5.5f, 12f)
            lineTo(11.5f, 18f)
        }
    }

    val Home: ImageVector by lazy {
        strokeIcon("Home") {
            moveTo(3.5f, 11.2f)
            lineTo(12f, 4f)
            lineTo(20.5f, 11.2f)
            moveTo(6f, 9.5f)
            lineTo(6f, 19f)
            arcTo(1.5f, 1.5f, 0f, false, false, 7.5f, 20.5f)
            lineTo(16.5f, 20.5f)
            arcTo(1.5f, 1.5f, 0f, false, false, 18f, 19f)
            lineTo(18f, 9.5f)
        }
    }

    val ViewCarousel: ImageVector by lazy {
        strokeIcon("ViewCarousel") {
            // Center app card
            moveTo(8f, 5.5f)
            lineTo(16f, 5.5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 17.5f, 7f)
            lineTo(17.5f, 17f)
            arcTo(1.5f, 1.5f, 0f, false, true, 16f, 18.5f)
            lineTo(8f, 18.5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 6.5f, 17f)
            lineTo(6.5f, 7f)
            arcTo(1.5f, 1.5f, 0f, false, true, 8f, 5.5f)
            close()
            // Side app peeks
            moveTo(3.5f, 8f)
            lineTo(3.5f, 16f)
            moveTo(20.5f, 8f)
            lineTo(20.5f, 16f)
        }
    }

    val Refresh: ImageVector by lazy {
        strokeIcon("Refresh") {
            moveTo(19.5f, 12f)
            arcTo(7.5f, 7.5f, 0f, true, true, 17.2f, 6.6f)
            moveTo(17.5f, 3.5f)
            lineTo(17.5f, 7.5f)
            lineTo(13.5f, 7.5f)
        }
    }

    val LinkOff: ImageVector by lazy {
        strokeIcon("LinkOff") {
            moveTo(9.5f, 14.5f)
            lineTo(7.8f, 16.2f)
            arcTo(3.5f, 3.5f, 0f, false, true, 2.8f, 11.2f)
            lineTo(5.6f, 8.4f)
            moveTo(14.5f, 9.5f)
            lineTo(16.2f, 7.8f)
            arcTo(3.5f, 3.5f, 0f, false, true, 21.2f, 12.8f)
            lineTo(18.4f, 15.6f)
            moveTo(4f, 4f)
            lineTo(20f, 20f)
        }
    }

    val Lan: ImageVector by lazy {
        strokeIcon("Lan") {
            // Top hub box
            moveTo(9.5f, 3.5f)
            lineTo(14.5f, 3.5f)
            lineTo(14.5f, 8f)
            lineTo(9.5f, 8f)
            close()
            // Branches
            moveTo(12f, 8f)
            lineTo(12f, 12.5f)
            moveTo(6.5f, 12.5f)
            lineTo(17.5f, 12.5f)
            moveTo(6.5f, 12.5f)
            lineTo(6.5f, 16f)
            moveTo(17.5f, 12.5f)
            lineTo(17.5f, 16f)
            // Bottom node boxes
            moveTo(4f, 16f)
            lineTo(9f, 16f)
            lineTo(9f, 20.5f)
            lineTo(4f, 20.5f)
            close()
            moveTo(15f, 16f)
            lineTo(20f, 16f)
            lineTo(20f, 20.5f)
            lineTo(15f, 20.5f)
            close()
        }
    }

    val ExpandMore: ImageVector by lazy {
        strokeIcon("ExpandMore") {
            moveTo(6f, 9.5f)
            lineTo(12f, 15.5f)
            lineTo(18f, 9.5f)
        }
    }

    val ExpandLess: ImageVector by lazy {
        strokeIcon("ExpandLess") {
            moveTo(6f, 14.5f)
            lineTo(12f, 8.5f)
            lineTo(18f, 14.5f)
        }
    }

    val SplitScreen: ImageVector by lazy {
        strokeIcon("SplitScreen") {
            // Outer rounded frame
            moveTo(5f, 4.5f)
            lineTo(19f, 4.5f)
            arcTo(2f, 2f, 0f, false, true, 21f, 6.5f)
            lineTo(21f, 17.5f)
            arcTo(2f, 2f, 0f, false, true, 19f, 19.5f)
            lineTo(5f, 19.5f)
            arcTo(2f, 2f, 0f, false, true, 3f, 17.5f)
            lineTo(3f, 6.5f)
            arcTo(2f, 2f, 0f, false, true, 5f, 4.5f)
            close()
            // Center vertical divider
            moveTo(12f, 4.5f)
            lineTo(12f, 19.5f)
        }
    }

    val SwapHoriz: ImageVector by lazy {
        strokeIcon("SwapHoriz") {
            moveTo(5f, 9f)
            lineTo(19f, 9f)
            moveTo(15.5f, 5.5f)
            lineTo(19f, 9f)
            lineTo(15.5f, 12.5f)
            moveTo(19f, 15.5f)
            lineTo(5f, 15.5f)
            moveTo(8.5f, 12f)
            lineTo(5f, 15.5f)
            lineTo(8.5f, 19f)
        }
    }

    val AppsMenu: ImageVector by lazy {
        strokeIcon("AppsMenu") {
            // 2x2 crisp rounded squares
            moveTo(5.5f, 5.5f)
            lineTo(9.5f, 5.5f)
            lineTo(9.5f, 9.5f)
            lineTo(5.5f, 9.5f)
            close()
            moveTo(14.5f, 5.5f)
            lineTo(18.5f, 5.5f)
            lineTo(18.5f, 9.5f)
            lineTo(14.5f, 9.5f)
            close()
            moveTo(5.5f, 14.5f)
            lineTo(9.5f, 14.5f)
            lineTo(9.5f, 18.5f)
            lineTo(5.5f, 18.5f)
            close()
            moveTo(14.5f, 14.5f)
            lineTo(18.5f, 14.5f)
            lineTo(18.5f, 18.5f)
            lineTo(14.5f, 18.5f)
            close()
        }
    }

    /** Crisp 3×3 automotive app launcher grid (CarPlay / Coolwalk style). */
    val AppsGrid: ImageVector by lazy {
        fillIcon("AppsGrid") {
            val coords = listOf(5.5f, 12f, 18.5f)
            val r = 1.85f
            for (cy in coords) {
                for (cx in coords) {
                    moveTo(cx + r, cy)
                    arcTo(r, r, 0f, true, false, cx - r, cy)
                    arcTo(r, r, 0f, true, false, cx + r, cy)
                    close()
                }
            }
        }
    }

    val Pause: ImageVector by lazy {
        fillIcon("Pause") {
            moveTo(6.5f, 5.5f)
            lineTo(10f, 5.5f)
            lineTo(10f, 18.5f)
            lineTo(6.5f, 18.5f)
            close()
            moveTo(14f, 5.5f)
            lineTo(17.5f, 5.5f)
            lineTo(17.5f, 18.5f)
            lineTo(14f, 18.5f)
            close()
        }
    }

    val SkipNext: ImageVector by lazy {
        fillIcon("SkipNext") {
            moveTo(6f, 6.5f)
            lineTo(14.2f, 12f)
            lineTo(6f, 17.5f)
            close()
            moveTo(16f, 6.5f)
            lineTo(18.3f, 6.5f)
            lineTo(18.3f, 17.5f)
            lineTo(16f, 17.5f)
            close()
        }
    }

    val SkipPrevious: ImageVector by lazy {
        fillIcon("SkipPrevious") {
            moveTo(18f, 6.5f)
            lineTo(9.8f, 12f)
            lineTo(18f, 17.5f)
            close()
            moveTo(5.7f, 6.5f)
            lineTo(8f, 6.5f)
            lineTo(8f, 17.5f)
            lineTo(5.7f, 17.5f)
            close()
        }
    }

    val MusicNote: ImageVector by lazy {
        strokeIcon("MusicNote") {
            moveTo(9f, 17.5f)
            arcTo(2.2f, 2.2f, 0f, true, false, 9f, 13.1f)
            arcTo(2.2f, 2.2f, 0f, true, false, 9f, 17.5f)
            moveTo(11.2f, 15.3f)
            lineTo(11.2f, 6f)
            lineTo(18.5f, 4.5f)
            lineTo(18.5f, 13.5f)
            moveTo(16.3f, 15.7f)
            arcTo(2.2f, 2.2f, 0f, true, false, 16.3f, 11.3f)
            arcTo(2.2f, 2.2f, 0f, true, false, 16.3f, 15.7f)
        }
    }

    val Mic: ImageVector by lazy {
        strokeIcon("Mic") {
            moveTo(12f, 3.5f)
            arcTo(3f, 3f, 0f, false, true, 15f, 6.5f)
            lineTo(15f, 11.5f)
            arcTo(3f, 3f, 0f, false, true, 9f, 11.5f)
            lineTo(9f, 6.5f)
            arcTo(3f, 3f, 0f, false, true, 12f, 3.5f)
            close()
            moveTo(6.2f, 11.5f)
            arcTo(5.8f, 5.8f, 0f, false, false, 17.8f, 11.5f)
            moveTo(12f, 17.3f)
            lineTo(12f, 20.5f)
            moveTo(9f, 20.5f)
            lineTo(15f, 20.5f)
        }
    }

    val SplitStacked: ImageVector by lazy {
        strokeIcon("SplitStacked") {
            moveTo(5f, 4.5f)
            lineTo(19f, 4.5f)
            arcTo(2f, 2f, 0f, false, true, 21f, 6.5f)
            lineTo(21f, 17.5f)
            arcTo(2f, 2f, 0f, false, true, 19f, 19.5f)
            lineTo(5f, 19.5f)
            arcTo(2f, 2f, 0f, false, true, 3f, 17.5f)
            lineTo(3f, 6.5f)
            arcTo(2f, 2f, 0f, false, true, 5f, 4.5f)
            close()
            moveTo(3f, 12f)
            lineTo(21f, 12f)
        }
    }

    val ExpandFull: ImageVector by lazy {
        strokeIcon("ExpandFull") {
            moveTo(15f, 4.5f)
            lineTo(19.5f, 4.5f)
            lineTo(19.5f, 9f)
            moveTo(19.5f, 4.5f)
            lineTo(13.8f, 10.2f)
            moveTo(9f, 19.5f)
            lineTo(4.5f, 19.5f)
            lineTo(4.5f, 15f)
            moveTo(4.5f, 19.5f)
            lineTo(10.2f, 13.8f)
        }
    }

    val SteeringWheel: ImageVector by lazy {
        strokeIcon("SteeringWheel") {
            moveTo(12f, 3f)
            arcTo(9f, 9f, 0f, true, false, 12f, 21f)
            arcTo(9f, 9f, 0f, true, false, 12f, 3f)
            moveTo(12f, 10f)
            arcTo(2f, 2f, 0f, true, false, 12f, 14f)
            arcTo(2f, 2f, 0f, true, false, 12f, 10f)
            moveTo(3.6f, 10.8f)
            lineTo(10f, 11.4f)
            moveTo(14f, 11.4f)
            lineTo(20.4f, 10.8f)
            moveTo(12f, 14f)
            lineTo(12f, 20.8f)
        }
    }

    val Notifications: ImageVector by lazy {
        strokeIcon("Notifications") {
            moveTo(6.5f, 10.5f)
            arcTo(5.5f, 5.5f, 0f, false, true, 17.5f, 10.5f)
            lineTo(17.5f, 15.2f)
            lineTo(19.5f, 17.5f)
            lineTo(4.5f, 17.5f)
            lineTo(6.5f, 15.2f)
            close()
            moveTo(10f, 17.8f)
            arcTo(2.1f, 2.1f, 0f, false, false, 14f, 17.8f)
        }
    }

    val VolumeUp: ImageVector by lazy {
        strokeIcon("VolumeUp") {
            moveTo(4.5f, 9.5f)
            lineTo(8.5f, 9.5f)
            lineTo(13f, 5.5f)
            lineTo(13f, 18.5f)
            lineTo(8.5f, 14.5f)
            lineTo(4.5f, 14.5f)
            close()
            moveTo(16.2f, 9.2f)
            arcTo(4f, 4f, 0f, false, true, 16.2f, 14.8f)
            moveTo(18.6f, 6.8f)
            arcTo(7.4f, 7.4f, 0f, false, true, 18.6f, 17.2f)
        }
    }

    val Send: ImageVector by lazy {
        strokeIcon("Send") {
            moveTo(3.5f, 11.8f)
            lineTo(20.5f, 4.5f)
            lineTo(15.2f, 20.5f)
            lineTo(11.4f, 13.8f)
            close()
            moveTo(11.4f, 13.8f)
            lineTo(20.5f, 4.5f)
        }
    }

    val PipFloat: ImageVector by lazy {
        strokeIcon("PipFloat") {
            // Outer screen frame
            moveTo(5f, 4.5f)
            lineTo(19f, 4.5f)
            arcTo(2f, 2f, 0f, false, true, 21f, 6.5f)
            lineTo(21f, 17.5f)
            arcTo(2f, 2f, 0f, false, true, 19f, 19.5f)
            lineTo(5f, 19.5f)
            arcTo(2f, 2f, 0f, false, true, 3f, 17.5f)
            lineTo(3f, 6.5f)
            arcTo(2f, 2f, 0f, false, true, 5f, 4.5f)
            close()
            // Floating rounded PiP card inside bottom-right
            moveTo(12.5f, 11.5f)
            lineTo(18f, 11.5f)
            arcTo(1f, 1f, 0f, false, true, 19f, 12.5f)
            lineTo(19f, 16.5f)
            arcTo(1f, 1f, 0f, false, true, 18f, 17.5f)
            lineTo(12.5f, 17.5f)
            arcTo(1f, 1f, 0f, false, true, 11.5f, 16.5f)
            lineTo(11.5f, 12.5f)
            arcTo(1f, 1f, 0f, false, true, 12.5f, 11.5f)
            close()
        }
    }

    val TurnRight: ImageVector by lazy {
        strokeIcon("TurnRight") {
            moveTo(9f, 19.5f)
            lineTo(9f, 9.5f)
            arcTo(3f, 3f, 0f, false, true, 12f, 6.5f)
            lineTo(18.5f, 6.5f)
            moveTo(15f, 3.5f)
            lineTo(18.5f, 6.5f)
            lineTo(15f, 9.5f)
        }
    }

    val TurnLeft: ImageVector by lazy {
        strokeIcon("TurnLeft") {
            moveTo(15f, 19.5f)
            lineTo(15f, 9.5f)
            arcTo(3f, 3f, 0f, false, false, 12f, 6.5f)
            lineTo(5.5f, 6.5f)
            moveTo(9f, 3.5f)
            lineTo(5.5f, 6.5f)
            lineTo(9f, 9.5f)
        }
    }

    val StraightArrow: ImageVector by lazy {
        strokeIcon("StraightArrow") {
            moveTo(12f, 20f)
            lineTo(12f, 4.5f)
            moveTo(8f, 8.5f)
            lineTo(12f, 4.5f)
            lineTo(16f, 8.5f)
        }
    }

    val UTurn: ImageVector by lazy {
        strokeIcon("UTurn") {
            moveTo(17f, 19.5f)
            lineTo(17f, 9.5f)
            arcTo(4.5f, 4.5f, 0f, false, false, 8f, 9.5f)
            lineTo(8f, 16.5f)
            moveTo(5f, 13.5f)
            lineTo(8f, 16.5f)
            lineTo(11f, 13.5f)
        }
    }

    val NavigationPin: ImageVector by lazy {
        strokeIcon("NavigationPin") {
            moveTo(12f, 3.5f)
            lineTo(19f, 20f)
            lineTo(12f, 16.5f)
            lineTo(5f, 20f)
            close()
        }
    }

    val WeatherSun: ImageVector by lazy {
        strokeIcon("WeatherSun") {
            moveTo(12f, 8f)
            arcTo(4f, 4f, 0f, true, false, 12f, 16f)
            arcTo(4f, 4f, 0f, true, false, 12f, 8f)
            moveTo(12f, 2.5f)
            lineTo(12f, 4.5f)
            moveTo(12f, 19.5f)
            lineTo(12f, 21.5f)
            moveTo(2.5f, 12f)
            lineTo(4.5f, 12f)
            moveTo(19.5f, 12f)
            lineTo(21.5f, 12f)
            moveTo(5.3f, 5.3f)
            lineTo(6.7f, 6.7f)
            moveTo(17.3f, 17.3f)
            lineTo(18.7f, 18.7f)
            moveTo(18.7f, 5.3f)
            lineTo(17.3f, 6.7f)
            moveTo(6.7f, 17.3f)
            lineTo(5.3f, 18.7f)
        }
    }

    val WeatherMoon: ImageVector by lazy {
        strokeIcon("WeatherMoon") {
            moveTo(19.5f, 14.5f)
            arcTo(8f, 8f, 0f, true, true, 10.5f, 4.5f)
            arcTo(6.2f, 6.2f, 0f, false, false, 19.5f, 14.5f)
            close()
        }
    }

    val WeatherPartlyCloudy: ImageVector by lazy {
        strokeIcon("WeatherPartlyCloudy") {
            // Sun peeking top-left
            moveTo(8.5f, 4f)
            lineTo(8.5f, 5.4f)
            moveTo(3.5f, 9f)
            lineTo(4.9f, 9f)
            moveTo(4.9f, 5.5f)
            lineTo(6f, 6.6f)
            moveTo(11.9f, 5.6f)
            lineTo(11.1f, 6.5f)
            moveTo(6.6f, 11.4f)
            arcTo(3.1f, 3.1f, 0f, true, true, 11.5f, 8.6f)
            // Cloud foreground
            moveTo(8f, 19f)
            lineTo(17.5f, 19f)
            arcTo(3.5f, 3.5f, 0f, false, false, 18f, 12.05f)
            arcTo(4.8f, 4.8f, 0f, false, false, 8.8f, 12.8f)
            arcTo(3.1f, 3.1f, 0f, false, false, 8f, 19f)
            close()
        }
    }

    val WeatherCloud: ImageVector by lazy {
        strokeIcon("WeatherCloud") {
            moveTo(6.8f, 18.5f)
            lineTo(17.5f, 18.5f)
            arcTo(4f, 4f, 0f, false, false, 18.1f, 10.6f)
            arcTo(5.5f, 5.5f, 0f, false, false, 7.5f, 11.5f)
            arcTo(3.6f, 3.6f, 0f, false, false, 6.8f, 18.5f)
            close()
        }
    }

    val WeatherRain: ImageVector by lazy {
        strokeIcon("WeatherRain") {
            moveTo(6.5f, 15f)
            lineTo(17.5f, 15f)
            arcTo(3.6f, 3.6f, 0f, false, false, 18f, 7.9f)
            arcTo(5.1f, 5.1f, 0f, false, false, 8.2f, 8.7f)
            arcTo(3.2f, 3.2f, 0f, false, false, 6.5f, 15f)
            close()
            moveTo(8.5f, 18f)
            lineTo(7.5f, 20.8f)
            moveTo(12.5f, 18f)
            lineTo(11.5f, 20.8f)
            moveTo(16.5f, 18f)
            lineTo(15.5f, 20.8f)
        }
    }

    val WeatherSnow: ImageVector by lazy {
        strokeIcon("WeatherSnow") {
            moveTo(6.5f, 14.5f)
            lineTo(17.5f, 14.5f)
            arcTo(3.6f, 3.6f, 0f, false, false, 18f, 7.4f)
            arcTo(5.1f, 5.1f, 0f, false, false, 8.2f, 8.2f)
            arcTo(3.2f, 3.2f, 0f, false, false, 6.5f, 14.5f)
            close()
            moveTo(8.5f, 18.2f)
            lineTo(8.51f, 18.2f)
            moveTo(12f, 19.6f)
            lineTo(12.01f, 19.6f)
            moveTo(15.5f, 18.2f)
            lineTo(15.51f, 18.2f)
        }
    }

    val WeatherFog: ImageVector by lazy {
        strokeIcon("WeatherFog") {
            moveTo(6.5f, 13.5f)
            lineTo(17.5f, 13.5f)
            arcTo(3.6f, 3.6f, 0f, false, false, 18f, 6.4f)
            arcTo(5.1f, 5.1f, 0f, false, false, 8.2f, 7.2f)
            arcTo(3.2f, 3.2f, 0f, false, false, 6.5f, 13.5f)
            close()
            moveTo(5f, 17f)
            lineTo(19f, 17f)
            moveTo(7f, 20.2f)
            lineTo(17f, 20.2f)
        }
    }

    val WeatherStorm: ImageVector by lazy {
        strokeIcon("WeatherStorm") {
            moveTo(6.5f, 14.5f)
            lineTo(17.5f, 14.5f)
            arcTo(3.6f, 3.6f, 0f, false, false, 18f, 7.4f)
            arcTo(5.1f, 5.1f, 0f, false, false, 8.2f, 8.2f)
            arcTo(3.2f, 3.2f, 0f, false, false, 6.5f, 14.5f)
            close()
            moveTo(13f, 14.5f)
            lineTo(10.5f, 18.2f)
            lineTo(13f, 18.2f)
            lineTo(11.3f, 21.5f)
        }
    }

    private fun strokeIcon(
        name: String,
        block: PathBuilder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = block,
        )
    }.build()

    private fun fillIcon(
        name: String,
        block: PathBuilder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            fill = SolidColor(Color.White),
            pathBuilder = block,
        )
    }.build()
}
