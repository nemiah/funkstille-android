package de.nemiah.funkstille

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSession
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Media watchdog. Media sessions are accessed the stable way: media
 * notifications (MediaStyle) carry the session Token in their extras —
 * "android.mediaSession" — and a MediaController can be built from it.
 * Requires this NotificationListenerService to be enabled by the user
 * (device owner can grant it silently — provisioning does that).
 *
 * Polls every 2 s:
 *  - attributes playing time to the music budget (works in background,
 *    screen off)
 *  - pauses playback when a block forbids music or the music budget is
 *    spent, re-pausing on every tick if the kid hits play again
 */
class MediaWatchService : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // package -> controller, learned from media notifications
    private val controllers = HashMap<String, MediaController>()
    private var lastEventPost = 0L

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "listener connected; known notifications: ${activeNotifications.size}")
        for (sbn in activeNotifications) {
            register(sbn)
        }
        scope.launch { mediaLoop() }
    }

    override fun onListenerDisconnected() {
        scope.cancel()
        synchronized(controllers) { controllers.clear() }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        register(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.notification.extras.get(TOKEN_EXTRA) == null) return
        synchronized(controllers) { controllers.remove(sbn.packageName) }
    }

    // ------------------------------------------------------------------

    private fun register(sbn: StatusBarNotification) {
        if (sbn.notification.extras.get(TOKEN_EXTRA) == null) return
        try {
            val token = sbn.notification.extras.getParcelable<MediaSession.Token>(TOKEN_EXTRA) ?: return
            val controller = MediaController(applicationContext, token)
            synchronized(controllers) { controllers[sbn.packageName] = controller }
        } catch (t: Throwable) {
            Log.w(TAG, "register controller failed for ${sbn.packageName}: ${t.message}")
        }
    }

    private fun playingController(): Pair<String, MediaController>? {
        synchronized(controllers) {
            for ((pkg, c) in controllers) {
                val state = c.playbackState
                if (state != null && state.state == android.media.session.PlaybackState.STATE_PLAYING) {
                    return pkg to c
                }
            }
        }
        return null
    }

    private fun mediaLoop() {
        scope.launch {
            while (scope.isActive) {
                try {
                    val playing = playingController()
                    if (playing != null) {
                        val (pkg, controller) = playing
                        MediaState.playingPackage = pkg
                        val mediaDecision = Engine.decideMedia(this@MediaWatchService, pkg)
                        // an app whose rule is currently blocked (budget, Zeitfenster,
                        // app rule, remote lock) must not make a sound — not in the
                        // foreground, not in the background, and not in PiP either
                        val appBlocked = !Engine.decide(this@MediaWatchService, pkg).allowed

                        if (mediaDecision != null || appBlocked) {
                            try {
                                controller.transportControls.pause()
                            } catch (_: Throwable) {
                            }
                            val now = System.currentTimeMillis()
                            if (now - lastEventPost > 60_000) {
                                lastEventPost = now
                                PbApi.postEvent(
                                    "media_paused",
                                    "Wiedergabe pausiert (${mediaDecision?.blockName ?: if (appBlocked) "App gesperrt" else "Budget aufgebraucht"})",
                                )
                            }
                        } else if (Engine.isMusicManaged(pkg)) {
                            // allowed playback of a music-scoped app burns the music budget
                            Engine.tickMusic(2_000)
                            CounterReporter.maybeReport(this@MediaWatchService)
                        }
                    } else {
                        MediaState.playingPackage = null
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "media loop error", t)
                }
                delay(2_000)
            }
        }
    }

    companion object {
        private const val TAG = "MediaWatch"
        private const val TOKEN_EXTRA = "android.mediaSession"

        object MediaState {
            @Volatile
            var playingPackage: String? = null
                internal set
        }
    }
}
