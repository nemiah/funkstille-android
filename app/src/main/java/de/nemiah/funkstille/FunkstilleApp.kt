package de.nemiah.funkstille

import android.app.Application

class FunkstilleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        WatchdogWorker.schedule(this)
    }
}
