package app.glass.sender.video

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface

data class DisplayGeometry(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val rotationDegrees: Int,
)

/**
 * Reads the active default display dimensions, density, and rotation cleanly across
 * OnePlus Open cover/unfolded states and orientation changes, even from a Service context.
 */
object DisplayGeometryHelper {

    fun queryDefaultDisplay(context: Context): DisplayGeometry {
        val dm = context.getSystemService(DisplayManager::class.java)
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)

        if (display != null) {
            val rotationDegrees = when (display.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }

            val size = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(size)

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)

            val width = if (size.x > 0) size.x else metrics.widthPixels
            val height = if (size.y > 0) size.y else metrics.heightPixels
            val density = if (metrics.densityDpi > 0) metrics.densityDpi else context.resources.displayMetrics.densityDpi

            if (width > 0 && height > 0) {
                return DisplayGeometry(
                    widthPx = width,
                    heightPx = height,
                    densityDpi = density,
                    rotationDegrees = rotationDegrees,
                )
            }
        }

        val fallback = context.resources.displayMetrics
        return DisplayGeometry(
            widthPx = fallback.widthPixels.coerceAtLeast(720),
            heightPx = fallback.heightPixels.coerceAtLeast(1280),
            densityDpi = fallback.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_DEFAULT),
            rotationDegrees = 0,
        )
    }
}
