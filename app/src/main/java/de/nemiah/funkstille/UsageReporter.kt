package de.nemiah.funkstille

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context

/**
 * Screens time from UsageStatsManager.
 *
 * Reports absolute per-day totals (totalTimeInForeground) — the server row
 * stores absolute minutes, so repeated uploads simply overwrite. Phase 2's
 * enforcement engine will additionally use the event log for real-time
 * foreground detection.
 */
class UsageReporter(private val context: Context) {

    data class UsageRow(val day: String, val pkg: String, val minutes: Int)

    fun hasUsageAccess(): Boolean {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(),
                context.packageName,
            )
            mode == AppOpsManager.MODE_ALLOWED
        } catch (t: Throwable) {
            false
        }
    }

    /** Daily foreground totals for the last 3 days (covers reset-time edges). */
    fun recentDailyStats(): List<UsageRow> {
        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val cal = java.util.Calendar.getInstance().apply {
                add(java.util.Calendar.DAY_OF_YEAR, -3)
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            val stats = usm.queryUsageStats(
                UsageStatsManager.INTERVAL_DAILY,
                cal.timeInMillis,
                System.currentTimeMillis(),
            ) ?: return emptyList()

            stats.asSequence()
                .filter { it.totalTimeInForeground > 60_000 }
                .filter { it.packageName != context.packageName }        // never report ourselves
                .filter { it.packageName != "com.android.systemui" }    // nor system surfaces
                .filter { !Engine.isCritical(context, it.packageName) }  // nor launcher/dialer
                .map {
                    UsageRow(
                        day = Store.dayOf(it.lastTimeUsed),
                        pkg = it.packageName,
                        minutes = ((it.totalTimeInForeground + 30_000) / 60_000).toInt(),
                    )
                }
                .toList()
        } catch (t: Throwable) {
            emptyList()
        }
    }
}
