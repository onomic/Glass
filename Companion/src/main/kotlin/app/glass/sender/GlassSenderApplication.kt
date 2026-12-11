package app.glass.sender

import android.app.Application
import app.glass.sender.network.SenderHostManager

class GlassSenderApplication : Application() {

    lateinit var hostManager: SenderHostManager
        private set

    override fun onCreate() {
        super.onCreate()
        hostManager = SenderHostManager(this)
    }
}
