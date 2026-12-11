package app.glass.receiver

import android.app.Application
import app.glass.receiver.network.ReceiverConnectionManager

class GlassReceiverApplication : Application() {

    lateinit var connectionManager: ReceiverConnectionManager
        private set

    override fun onCreate() {
        super.onCreate()
        connectionManager = ReceiverConnectionManager(this)
    }
}
