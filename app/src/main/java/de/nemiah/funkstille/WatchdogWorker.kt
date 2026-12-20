package de.nemiah.funkstille

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Keep-alive watchdog: OEM battery "optimization" can kill the sync service
 * silently. This periodic worker (15 min) revives it whenever needed.
 *
 * The worker promotes itself to foreground first (newer Androids forbid
 * background foreground-service starts), starts the service, then finishes.
 */
class WatchdogWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!Store.isPaired) return Result.success()

        try {
            setForeground(foregroundInfo())
        } catch (_: Throwable) {
            // being foreground is best-effort — on older Androids we may
            // start the service directly from the background
        }

        SyncService.start(applicationContext, loopsOnly = false)
        return Result.success()
    }

    private fun foregroundInfo(): ForegroundInfo {
        val notification: Notification =
            NotificationCompat.Builder(applicationContext, "sync")
                .setSmallIcon(R.drawable.ic_stat_funkstille)
                .setContentTitle(applicationContext.getString(R.string.app_name))
                .setContentText(applicationContext.getString(R.string.sync_notification))
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
        return if (Build.VERSION.SDK_INT >= 34) {
            ForegroundInfo(WATCHDOG_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            ForegroundInfo(WATCHDOG_NOTIF_ID, notification)
        }
    }

    companion object {
        private const val WORK_NAME = "funkstille-watchdog"
        private const val WATCHDOG_NOTIF_ID = 10

        /** Idempotent registration — called at every process start. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP, // don't reset the 15-min timer constantly
                request,
            )
        }
    }
}
