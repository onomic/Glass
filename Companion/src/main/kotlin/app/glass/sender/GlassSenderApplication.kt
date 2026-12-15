package app.glass.sender

import android.app.Application
import app.glass.sender.network.SenderHostManager

class GlassSenderApplication : Application() {

    lateinit var hostManager: SenderHostManager
        private set

    override fun onCreate() {
        super.onCreate()
        // Keep the isolated :carhome UI process lightweight — TCP servers & Shizuku run only in the main process.
        val procName = getProcessName().orEmpty()
        if (!procName.endsWith(":carhome")) {
            hostManager = SenderHostManager(this)
        }
    }
}
