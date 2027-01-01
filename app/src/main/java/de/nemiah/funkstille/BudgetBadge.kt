package de.nemiah.funkstille

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * Floating always-on-top mini display of both remaining budgets — the kid
 * sees "📺 24m · 🎵 2h05" over every app, without opening anything.
 *
 * Rules of the road:
 *  - never touchable, never focusable (FLAG_NOT_*) — pure passenger info,
 *    it can never block a tap underneath it
 *  - hidden while our own surfaces are up (MainActivity, the PIN wall) so it
 *    never covers an input row or our own status card
 *  - lives in the SyncService process: dies with it, and the a11y-rebind /
 *    watchdog revival brings it back with the first 30 s watcher tick
 *  - per-device toggle in the app (Store.badgeOn), default off — Mathilda
 *    gets it switched on, the others opt in themselves
 */
object BudgetBadge {

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var view: TextView? = null
    private var attached = false
    private var shownPosition: String = ""
    private var shownLandscape = false
    private var rotationWatched = false
    private var lastScreen = 0
    private var lastMusic = 0

    /** Rotation must fix the pill in ~0.5s, not on the next 30s tick —
     *  ACTION_CONFIGURATION_CHANGED fires on every orientation flip. */
    private fun watchRotation(app: Context) {
        if (rotationWatched) return
        rotationWatched = true
        app.registerReceiver(
            object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context?, i: android.content.Intent?) {
                    val landscape = app.resources.displayMetrics.let { it.widthPixels > it.heightPixels }
                    if (attached && landscape != shownLandscape) {
                        // small debounce — config broadcasts arrive in bursts
                        mainHandler.removeCallbacksAndMessages(null)
                        mainHandler.postDelayed({ attachOrUpdate(app, lastScreen, lastMusic) }, 500)
                    }
                }
            },
            android.content.IntentFilter(android.content.Intent.ACTION_CONFIGURATION_CHANGED),
        )
    }

    /** minutes -> "24m" / "2h05m"; Int.MAX_VALUE (no policy yet) -> "—" */
    private fun fmt(min: Int): String = when {
        min == Int.MAX_VALUE -> "—"
        min < 60 -> "${min}m"
        else -> "${min / 60}h${if (min % 60 > 0) "%02d".format(min % 60) + "" else ""}"
    }

    fun update(context: Context, screenMin: Int, musicMin: Int) {
        // WindowManager.addView needs a Looper thread — the watcher ticks on
        // a coroutine worker, so all view plumbing rides the main looper
        val app = context.applicationContext
        mainHandler.post { attachOrUpdate(app, screenMin, musicMin) }
    }

    fun hide(context: Context) {
        if (!attached) return
        val app = context.applicationContext
        mainHandler.post { detach(app) }
    }

    private fun attachOrUpdate(context: Context, screenMin: Int, musicMin: Int) {
        lastScreen = screenMin
        lastMusic = musicMin
        watchRotation(context.applicationContext)
        // the console policy is the single source of truth — a local toggle
        // would hand the kid a kill switch
        val policy = Policy.cached()
        if (policy?.badgeVisible != true || MainActivity.resumed || BlockOverlayActivity.protectedWallVisible) {
            detach(context)
            return
        }

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val text = "📺 ${fmt(screenMin)}  ·  🎵 ${fmt(musicMin)}"
        val position = policy.badgePosition
        val landscape = context.resources.displayMetrics.let { it.widthPixels > it.heightPixels }

        if (attached) {
            // a position change OR an orientation flip needs a re-attach —
            // cheap enough on the 30s tick; text-only otherwise
            if (position == shownPosition && landscape == shownLandscape) {
                view?.text = text
                return
            }
            detach(context)
        }

        // offsets in dp — OneUI's fixed dock eats the bottom ~2cm of the
        // home screen, so bottom presets must clear it on every density
        val dp = context.resources.displayMetrics.density
        // landscape: 3mm from the edges (≈19dp at every density) — the kid
        // wants the pill tucked right into the corner, not hovering
        val (edgeX, topY, bottomY) = if (landscape) Triple(19, 44, 19) else Triple(8, 34, 110)

        val tv = TextView(context).apply {
            this.text = text
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFE5E7EB.toInt())
            textSize = 13f
            setPadding(28, 14, 28, 14)
            background = GradientDrawable().apply {
                cornerRadius = 48f
                setColor(0xCC0F261B.toInt()) // the console's dark green, translucent
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            // translucent so the pill's rounded corners stay soft
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            // console presets — offsets in dp so every screen density
            // lands the pill in the same physical spot; bottom presets
            // clear OneUI's fixed dock ("1cm höher" measured in the flesh)
            val (g, gx, gy) = when (position) {
                "top_left" -> Triple(Gravity.TOP or Gravity.START, edgeX, topY)
                "top_center" -> Triple(Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, topY)
                "bottom_left" -> Triple(Gravity.BOTTOM or Gravity.START, edgeX, bottomY)
                "bottom_center" -> Triple(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, bottomY)
                "bottom_right" -> Triple(Gravity.BOTTOM or Gravity.END, edgeX, bottomY)
                else -> Triple(Gravity.TOP or Gravity.END, edgeX, topY) // top_right
            }
            gravity = g
            x = (gx * dp).toInt()
            y = (gy * dp).toInt()
        }

        try {
            wm.addView(tv, params)
            view = tv
            attached = true
            shownPosition = position
            shownLandscape = landscape
            android.util.Log.i("BudgetBadge", "attached @$position: $text")
        } catch (t: Throwable) {
            // overlay permission quirks must never take the watcher down
            android.util.Log.w("BudgetBadge", "addView failed", t)
        }
    }

    private fun detach(context: Context) {
        if (!attached) return
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            view?.let { wm.removeView(it) }
        } catch (_: Throwable) {
        }
        view = null
        attached = false
        shownPosition = ""
        shownLandscape = false
    }
}
