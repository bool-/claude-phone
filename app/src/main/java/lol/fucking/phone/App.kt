package lol.fucking.phone

import android.app.Application
import lol.fucking.phone.shell.ShellBridge

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Shizuku hands us its binder whenever it starts (including after a reboot once the user
        // restarts Shizuku). The bridge re-arms the hotword watch automatically when that happens.
        ShellBridge.init(this)
    }
}
