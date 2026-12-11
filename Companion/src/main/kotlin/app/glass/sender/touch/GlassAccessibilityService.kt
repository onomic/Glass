package app.glass.sender.touch

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AccessibilityService enabling touch gesture injection (taps, continuous drags) and
 * global navigation actions (Back, Home, Recents) from the Glass car display.
 *
 * Gesture dispatch wiring is added in Milestone 4; registering the service now lets
 * the user enable and verify it in Android Accessibility settings immediately.
 */
class GlassAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Glass only injects gestures and global nav actions; it does not inspect UI content.
    }

    override fun onInterrupt() {
        // Active gestures (Milestone 4) will be safely finalized here.
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: GlassAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }
}
