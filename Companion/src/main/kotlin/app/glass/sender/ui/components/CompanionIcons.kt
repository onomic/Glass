package app.glass.sender.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight, unified vector icons matching Glass's automotive aesthetic without
 * pulling in the ~45 MB material-icons-extended library.
 */
object CompanionIcons {

    val Phonelink: ImageVector by lazy {
        strokeIcon("Phonelink") {
            moveTo(3f, 6.5f)
            arcTo(2f, 2f, 0f, false, true, 5f, 4.5f)
            lineTo(17f, 4.5f)
            arcTo(2f, 2f, 0f, false, true, 19f, 6.5f)
            lineTo(19f, 8.5f)
            moveTo(3f, 6.5f)
            lineTo(3f, 16.5f)
            arcTo(2f, 2f, 0f, false, false, 5f, 18.5f)
            lineTo(11f, 18.5f)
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

    val Cast: ImageVector by lazy {
        strokeIcon("Cast") {
            moveTo(3f, 8f)
            lineTo(3f, 6.5f)
            arcTo(2f, 2f, 0f, false, true, 5f, 4.5f)
            lineTo(19f, 4.5f)
            arcTo(2f, 2f, 0f, false, true, 21f, 6.5f)
            lineTo(21f, 17.5f)
            arcTo(2f, 2f, 0f, false, true, 19f, 19.5f)
            lineTo(14f, 19.5f)
            // Cast waves bottom-left
            moveTo(3f, 19.5f)
            lineTo(3.01f, 19.5f)
            moveTo(3f, 15.5f)
            arcTo(4f, 4f, 0f, false, true, 7f, 19.5f)
            moveTo(3f, 11.5f)
            arcTo(8f, 8f, 0f, false, true, 11f, 19.5f)
        }
    }

    val CastConnected: ImageVector by lazy {
        strokeIcon("CastConnected") {
            moveTo(3f, 8f)
            lineTo(3f, 6.5f)
            arcTo(2f, 2f, 0f, false, true, 5f, 4.5f)
            lineTo(19f, 4.5f)
            arcTo(2f, 2f, 0f, false, true, 21f, 6.5f)
            lineTo(21f, 17.5f)
            arcTo(2f, 2f, 0f, false, true, 19f, 19.5f)
            lineTo(14f, 19.5f)
            // Inner live indicator frame
            moveTo(8f, 8.5f)
            lineTo(17f, 8.5f)
            lineTo(17f, 14.5f)
            lineTo(12.5f, 14.5f)
            // Cast waves
            moveTo(3f, 19.5f)
            lineTo(3.01f, 19.5f)
            moveTo(3f, 15.5f)
            arcTo(4f, 4f, 0f, false, true, 7f, 19.5f)
            moveTo(3f, 11.5f)
            arcTo(8f, 8f, 0f, false, true, 11f, 19.5f)
        }
    }

    val StopCircle: ImageVector by lazy {
        strokeIcon("StopCircle") {
            moveTo(12f, 2.5f)
            arcTo(9.5f, 9.5f, 0f, true, false, 12f, 21.5f)
            arcTo(9.5f, 9.5f, 0f, true, false, 12f, 2.5f)
            moveTo(9f, 9f)
            lineTo(15f, 9f)
            lineTo(15f, 15f)
            lineTo(9f, 15f)
            close()
        }
    }

    val DarkMode: ImageVector by lazy {
        strokeIcon("DarkMode") {
            moveTo(20f, 14.8f)
            arcTo(8.5f, 8.5f, 0f, true, true, 11.2f, 4f)
            arcTo(6.6f, 6.6f, 0f, false, false, 20f, 14.8f)
            close()
        }
    }

    val DirectionsCar: ImageVector by lazy {
        strokeIcon("DirectionsCar") {
            moveTo(5f, 11f)
            lineTo(7f, 6f)
            arcTo(1.5f, 1.5f, 0f, false, true, 8.4f, 5f)
            lineTo(15.6f, 5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 17f, 6f)
            lineTo(19f, 11f)
            moveTo(4f, 11f)
            lineTo(20f, 11f)
            arcTo(1.5f, 1.5f, 0f, false, true, 21.5f, 12.5f)
            lineTo(21.5f, 17f)
            lineTo(2.5f, 17f)
            lineTo(2.5f, 12.5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 4f, 11f)
            close()
            moveTo(5.5f, 17f)
            lineTo(5.5f, 19.5f)
            moveTo(18.5f, 17f)
            lineTo(18.5f, 19.5f)
            moveTo(6.5f, 14f)
            lineTo(7.5f, 14f)
            moveTo(16.5f, 14f)
            lineTo(17.5f, 14f)
        }
    }

    val TouchApp: ImageVector by lazy {
        strokeIcon("TouchApp") {
            moveTo(7.5f, 9.2f)
            arcTo(4.8f, 4.8f, 0f, true, true, 16.5f, 9.2f)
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

    val NotificationsActive: ImageVector by lazy {
        strokeIcon("NotificationsActive") {
            moveTo(6.5f, 15.5f)
            lineTo(6.5f, 10.5f)
            arcTo(5.5f, 5.5f, 0f, false, true, 17.5f, 10.5f)
            lineTo(17.5f, 15.5f)
            lineTo(19.5f, 17.5f)
            lineTo(4.5f, 17.5f)
            close()
            moveTo(10f, 20.5f)
            arcTo(2.2f, 2.2f, 0f, false, false, 14f, 20.5f)
        }
    }

    val BatteryCharging: ImageVector by lazy {
        strokeIcon("BatteryCharging") {
            moveTo(7.5f, 5f)
            lineTo(16.5f, 5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 18f, 6.5f)
            lineTo(18f, 19.5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 16.5f, 21f)
            lineTo(7.5f, 21f)
            arcTo(1.5f, 1.5f, 0f, false, true, 6f, 19.5f)
            lineTo(6f, 6.5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 7.5f, 5f)
            close()
            moveTo(10f, 2.8f)
            lineTo(14f, 2.8f)
            moveTo(12.5f, 9f)
            lineTo(10f, 13.5f)
            lineTo(12.5f, 13.5f)
            lineTo(11.5f, 17.2f)
            lineTo(14f, 12.7f)
            lineTo(11.5f, 12.7f)
        }
    }

    val WifiTethering: ImageVector by lazy {
        strokeIcon("WifiTethering") {
            moveTo(12f, 12.2f)
            arcTo(1.2f, 1.2f, 0f, true, false, 12f, 14.6f)
            arcTo(1.2f, 1.2f, 0f, true, false, 12f, 12.2f)
            moveTo(8.6f, 16.8f)
            arcTo(4.8f, 4.8f, 0f, true, true, 15.4f, 16.8f)
            moveTo(5.6f, 19.6f)
            arcTo(8.8f, 8.8f, 0f, true, true, 18.4f, 19.6f)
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

    val ChevronRight: ImageVector by lazy {
        strokeIcon("ChevronRight") {
            moveTo(9.5f, 6f)
            lineTo(15.5f, 12f)
            lineTo(9.5f, 18f)
        }
    }

    val Search: ImageVector by lazy {
        strokeIcon("Search") {
            moveTo(10.5f, 3.5f)
            arcTo(7f, 7f, 0f, true, false, 10.5f, 17.5f)
            arcTo(7f, 7f, 0f, true, false, 10.5f, 3.5f)
            moveTo(15.8f, 15.8f)
            lineTo(20.5f, 20.5f)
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

    val Settings: ImageVector by lazy {
        strokeIcon("Settings") {
            // Center hub
            moveTo(12f, 9.2f)
            arcTo(2.8f, 2.8f, 0f, true, false, 12f, 14.8f)
            arcTo(2.8f, 2.8f, 0f, true, false, 12f, 9.2f)
            // Outer gear ring
            moveTo(12f, 5.9f)
            arcTo(6.1f, 6.1f, 0f, true, false, 12f, 18.1f)
            arcTo(6.1f, 6.1f, 0f, true, false, 12f, 5.9f)
            // 8 gear teeth
            moveTo(12f, 5.9f)
            lineTo(12f, 3.0f)
            moveTo(12f, 18.1f)
            lineTo(12f, 21.0f)
            moveTo(5.9f, 12f)
            lineTo(3.0f, 12f)
            moveTo(18.1f, 12f)
            lineTo(21.0f, 12f)
            moveTo(16.3f, 7.7f)
            lineTo(18.4f, 5.6f)
            moveTo(16.3f, 16.3f)
            lineTo(18.4f, 18.4f)
            moveTo(7.7f, 16.3f)
            lineTo(5.6f, 18.4f)
            moveTo(7.7f, 7.7f)
            lineTo(5.6f, 5.6f)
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
}
