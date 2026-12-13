package app.glass.sender.media

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Privileged Notification Listener Service powering:
 * - Milestone 6: Live `MediaSessionManager` Now Playing widget (album art, title, artist, controls)
 * - Milestone 7: Smart automotive incoming message & call alerts with inline `RemoteInput` reply
 */
class GlassNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        Log.i(TAG, "GlassNotificationListenerService connected")
        onConnectionChanged?.invoke(true)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _isConnected.value = false
        Log.i(TAG, "GlassNotificationListenerService disconnected")
        onConnectionChanged?.invoke(false)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // Reserved for Milestone 7 smart automotive message banners
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // Reserved for Milestone 7 smart automotive message banners
    }

    companion object {
        private const val TAG = "GlassNotifListener"

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        @Volatile
        var onConnectionChanged: ((Boolean) -> Unit)? = null
    }
}
