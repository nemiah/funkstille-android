package de.nemiah.funkstille

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent

/**
 * Single-purpose accessibility service: observes window-state changes to know
 * which app is in the foreground — the one reliable, OEM-independent signal.
 * No window content is read; this is a usage-monitoring tool (per the Play
 * policy declaration — irrelevant for sideloaded builds).
 */
class FgWatchService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        ForegroundState.serviceConnected = true
        try {
            // OneUI kills our process even while whitelisted (doze list AND
            // standby bucket are irrelevant to its own device-care layer).
            // The OS rebinds the accessibility service right away — which
            // revives the process but NOT the sync service. Piggyback on
            // the rebind: pull the sync service up too instead of waiting
            // for the 15-minute WorkManager watchdog.
            // loopsOnly=true: no command catch-up, no extra network — the
            // watcher and the ticks are what matters here.
            SyncService.start(this, loopsOnly = true)
        } catch (_: Throwable) {
            // never let a bookkeeping error kill the a11y connection
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString() ?: ""
        android.util.Log.i("FgWatch", "a11y event: $pkg ($cls)")
        if (pkg == "com.android.systemui") return

        // instant reaction path for tamper-critical surfaces — does not
        // depend on the SyncService watcher (which may be crashed/dead):
        // a kid racing the uninstall taps must meet the wall immediately
        if (pkg != packageName && Engine.isProtectedSurface(pkg)) {
            Thread { ProtectWall.onForegroundEvent(this, pkg) }.start()
        }

        // Our own OVERLAY windows (BlockOverlayActivity / SAW cover) must
        // NOT become "the foreground" or the wall would dismiss itself. But
        // the real MainActivity IS a legitimate foreground: without tracking
        // it, a wall shown over a blocked app stayed visible when the user
        // simply switched to Funkstille itself ("blocked the Funkstille app")
        val ownMainWindow = pkg == packageName && cls.endsWith("MainActivity")
        if (pkg == packageName && !ownMainWindow) return
        if (pkg == "com.android.settings") maybeReportSettings()
        ForegroundState.packageName = pkg
    }

    /** A kid digging through system settings is the precondition for every
     *  standard-tier bypass — the parent feed should know about it. */
    private fun maybeReportSettings() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSettingsEvent < 15 * 60_000L) return
        lastSettingsEvent = now
        Thread {
            PbApi.postEvent("tamper", "Systemeinstellungen geöffnet")
        }.start()
    }

    override fun onInterrupt() {}
}

/** Shared foreground knowledge; read by the SyncService watcher loop. */
object ForegroundState {
    @Volatile
    var packageName: String? = null

    @Volatile
    var serviceConnected: Boolean = false
}

/** Companion for FgWatchService rate limiting. */
private var lastSettingsEvent = 0L
