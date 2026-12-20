package de.nemiah.funkstille

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Store.isPaired) return
        Log.i("BootReceiver", "boot completed, restarting sync service")
        SyncService.start(context)
        WatchdogWorker.schedule(context)
    }
}
