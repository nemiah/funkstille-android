package de.nemiah.funkstille

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager

/**
 * Instant wall for protected system surfaces (Settings / uninstall flows).
 *
 * The SyncService watcher loop reacts on a 2-second cadence — fast enough
 * for passive blocks, but a kid racing through "App-Info → Deaktivieren &
 * deinstallieren → OK" could beat it, and a crashed/SMS-dead SyncService
 * removed the protection entirely. This wall therefore rides on the
 * AccessibilityService event stream (every window change, instantly) and
 * only leans on the app's own services for nothing:
 *
 *  1. a full-screen SAW cover window eats all touches within milliseconds
 *  2. the focusable BlockOverlayActivity (with the PIN row) draws on top
 *     and removes the cover as soon as it is up
 *
 * If the activity can't launch (BAL-restricted), the cover alone stays as
 * a passive shield until the next accessibility event decides otherwise.
 */
object ProtectWall {

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var cover: View? = null

    fun onForegroundEvent(context: Context, pkg: String) {
        val decision = Engine.decide(context, pkg)
        if (decision.allowed) {
            // leaving the protected area (or a grace window opened) —
            // remove any leftover cover instantly
            if (cover != null) dismissCover(context)
            return
        }
        if (decision.reason != "protected") return // watcher loop owns the rest

        show(context, pkg)
    }

    fun show(context: Context, pkg: String) {
        android.util.Log.i("ProtectWall", "protected surface opened: $pkg")
        handler.post {
            try {
                if (cover == null && Settings.canDrawOverlays(context)) {
                    val wm =
                        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val view = android.view.LayoutInflater.from(context)
                        .inflate(R.layout.activity_block, null)
                    val params = WindowManager.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        android.graphics.PixelFormat.TRANSLUCENT,
                    )
                    // title texts — the activity wall replaces this in a moment
                    view.findViewById<android.widget.TextView>(R.id.blockTitle)
                        ?.setText(R.string.protect_title)
                    view.findViewById<android.widget.TextView>(R.id.blockSubtitle)
                        ?.setText(R.string.protect_subtitle)
                    wm.addView(view, params)
                    cover = view
                    android.util.Log.i("ProtectWall", "SAW cover added")
                }
            } catch (t: Throwable) {
                android.util.Log.w("ProtectWall", "SAW cover failed: ${t.message}")
            }
        }

        // the focusable wall — passive variant: no input on it, but it stays
        // dismiss-proof (BACK swallowed for protected) and relaunches as soon
        // as it is not VISIBLE anymore (HOME + Recents-resume blind spot)
        if (!BlockOverlayActivity.protectedWallVisible) {
            try {
                val intent = Intent(context, BlockOverlayActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION,
                    )
                    .putExtra("reason", "protected")
                    .putExtra("pkg", pkg)
                context.startActivity(intent)
                android.util.Log.i("ProtectWall", "wall activity launched")
            } catch (t: Throwable) {
                android.util.Log.w("ProtectWall", "wall launch failed: ${t.message} — cover stays")
                // BAL-restricted: the SAW cover alone shields for now
            }
        }
    }

    fun dismissCover(context: Context) {
        handler.post {
            try {
                cover?.let {
                    val wm =
                        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    wm.removeView(it)
                }
                if (cover != null) android.util.Log.i("ProtectWall", "SAW cover removed")
            } catch (_: Throwable) {
            }
            cover = null
        }
    }
}
