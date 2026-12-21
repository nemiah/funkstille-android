package de.nemiah.funkstille

import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Full-screen lock shown over a disallowed foreground app. Self-dismisses as
 * soon as the foreground app becomes allowed again (or after a parent grant /
 * pause). Re-launched by the watcher loop if the kid dismisses it.
 */
class BlockOverlayActivity : AppCompatActivity() {

    companion object {
        /** Live flag of the protected-surface PIN wall — SyncService must not
         *  relaunch the overlay every 12 s or it would swallow the PIN input. */
        @Volatile
        var protectedWallUp: Boolean = false

        /** The wall can be ALIVE but BACKGROUNDED (kid pressed HOME and
         *  later resumed the Settings task from Recents — Nothing OS fires
         *  no a11y event on task resume). Existence alone must never block
         *  the relaunch; only a wall that is actually visible does. */
        @Volatile
        var protectedWallVisible: Boolean = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var reason = "block"
    private var blockName: String? = null
    private var targetPkg: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_block)
        applyImeInsetPadding(findViewById(R.id.blockRoot))

        reason = intent.getStringExtra("reason") ?: "block"
        blockName = intent.getStringExtra("block")
        targetPkg = intent.getStringExtra("pkg") ?: ""
        if (reason == "protected") protectedWallUp = true
        // NOTE: the instant SAW cover (ProtectWall) is intentionally NOT
        // dismissed here. When Settings' uninstall/disable screens won the
        // Z-order race and this activity starts BEHIND them, dismissing the
        // cover in onCreate is exactly what freed the kill button once.
        // The cover goes away only when this wall is truly focused on top
        // (onWindowFocusChanged) or when the foreground legitimately moves on.

        val title = findViewById<TextView>(R.id.blockTitle)
        val subtitle = findViewById<TextView>(R.id.blockSubtitle)
        val info = findViewById<TextView>(R.id.blockInfo)

        val p = Policy.cached()
        when (reason) {
            "block" -> {
                val b = Engine.activeBlock()
                title.text = getString(R.string.block_title_time, b?.name ?: blockName ?: "")
                subtitle.text = getString(R.string.block_until, b?.endHHmm ?: "—")
            }
            "screen_budget" -> {
                title.text = getString(R.string.block_title_screen)
                subtitle.text = getString(R.string.block_reset_at, p?.screenReset ?: "00:00")
            }
            "music_budget" -> {
                title.text = getString(R.string.block_title_music)
                subtitle.text = getString(R.string.block_reset_at, p?.musicReset ?: "00:00")
            }
            "app_blocked" -> {
                title.text = getString(R.string.block_title_app)
                subtitle.text = getString(R.string.block_subtitle_app)
                showAppLabel()
            }
            "remote_lock" -> {
                title.text = getString(R.string.block_title_remote)
                subtitle.text = getString(R.string.block_subtitle_remote)
                showAppLabel()
            }
            "protected" -> {
                title.text = getString(R.string.protect_title)
                subtitle.text = getString(R.string.protect_subtitle)
                showAppLabel()
                findViewById<android.widget.LinearLayout>(R.id.blockHintBox).visibility =
                    android.view.View.VISIBLE
                setupProtectedPin()
            }
            else -> {
                title.text = getString(R.string.block_title_time, "")
                subtitle.text = ""
            }
        }

        // budgets visualised as bars; blockInfo is reserved for lockout
        // countdowns and stays hidden otherwise
        Engine.loadCounters()
        BudgetUi.fill(this, findViewById(android.R.id.content))
        info.visibility = android.view.View.GONE

        // stay exactly as long as the underlying situation is blocked —
        // re-check every 1.5 s; dismiss when the foreground app becomes allowed
        // (real switch, pause started, grant arrived, remote unlock...)
        scope.launch {
            delay(1_200)
            while (isActive) {
                delay(1_500)
                val fgNow =
                    if (ForegroundState.serviceConnected) ForegroundState.packageName
                    else currentForegroundPackage()
                if (fgNow == null) continue
                // switching to the Funkstille main screen is always allowed —
                // a lingering wall over it is a bug, not protection
                if (fgNow == packageName) {
                    finish()
                    break
                }
                if (reason == "protected") {
                    // the PIN wall NEVER follows other windows: the keyboard
                    // (com.google.android.inputmethod.*) opening for the PIN
                    // input looked like "foreground became allowed" and made
                    // the wall dismiss ITSELF while the parent typed. It only
                    // leaves via a correct PIN (finish() from the click),
                    // a grace/pause, or HOME backgrounding it.
                    if (Engine.isProtectedSurface(fgNow) && fgNow != targetPkg) {
                        targetPkg = fgNow // navigation inside Settings
                    }
                    if (Engine.decide(this@BlockOverlayActivity, targetPkg).allowed) {
                        finish()
                        break
                    }
                    continue
                }
                if (fgNow != targetPkg) targetPkg = fgNow
                val decision = Engine.decide(this@BlockOverlayActivity, targetPkg)
                if (decision.allowed) {
                    finish()
                    break
                }
            }
        }
    }

    /** The protected wall must survive the BACK button. A back-dismissable
     *  wall + no-resume-event (Nothing OS fires no a11y event when the
     *  covered settings activity merely resumes) opened a blind window in
     *  which the "Deaktivieren & deinstallieren" chain ran free — the
     *  uninstall that actually slipped through came exactly this way. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        android.util.Log.i("WallDebug", "onBackPressed reason=$reason")
        if (reason != "protected") {
            super.onBackPressed()
        }
        // protected: swallowed on purpose — HOME (leaving Settings) still
        // works and dismisses through the normal watcher path
    }

    override fun onPause() {
        super.onPause()
        android.util.Log.i("WallDebug", "onPause reason=$reason")
    }

    private var backSwallower: android.window.OnBackInvokedCallback? = null

    override fun onStart() {
        super.onStart()
        android.util.Log.i("WallDebug", "onStart reason=$reason")
        if (reason == "protected") protectedWallVisible = true
        // Nothing OS (targetSdk 36) routes BACK through the modern
        // OnBackInvokedDispatcher and finishes the activity WITHOUT ever
        // calling the legacy onBackPressed — the wall has to register its
        // own callback or a single BACK press kills it (observed live)
        if (reason == "protected" && Build.VERSION.SDK_INT >= 33) {
            try {
                val cb = android.window.OnBackInvokedCallback {
                    android.util.Log.i("WallDebug", "onBackInvoked — swallowed (protected)")
                }
                onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    cb,
                )
                backSwallower = cb
            } catch (t: Throwable) {
                android.util.Log.w("WallDebug", "back callback registration failed", t)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        android.util.Log.i("WallDebug", "onStop reason=$reason")
        backSwallower?.let {
            try {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            } catch (_: Throwable) {
            }
            backSwallower = null
        }
        // backgrounded (e.g. HOME pressed): the wall instance stays alive but
        // is no longer VISIBLE — the watcher/ProtectWall may relaunch a fresh
        // one (Nothing OS fires no a11y event on task resume, so a wall that
        // merely "exists" must never block the relaunch)
        if (reason == "protected") protectedWallVisible = false
    }

    /** gray line naming the blocked app — resolves the package label,
     *  falls back to the raw package if the app is gone. */
    private fun showAppLabel() {
        if (targetPkg.isBlank()) return
        val label =
            try {
                packageManager.getApplicationLabel(
                    packageManager.getApplicationInfo(targetPkg, 0),
                ).toString()
            } catch (_: Throwable) {
                targetPkg
            }
        findViewById<TextView>(R.id.blockAppName).apply {
            text = label
            visibility = android.view.View.VISIBLE
        }
    }

    override fun onDestroy() {
        if (reason == "protected") protectedWallUp = false
        android.util.Log.i("WallDebug", "onDestroy reason=$reason")
        scope.cancel()
        super.onDestroy()
    }

    /** The wall (protected variant) is only allowed to release the instant
     *  SAW cover once it is ACTUALLY on top and interactive — a wall that
     *  started behind Settings' uninstall screens must keep the cover up so
     *  the kill buttons stay untouchable. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (reason == "protected" && hasFocus) {
            ProtectWall.dismissCover(this)
        }
    }

    /** PIN row on the protected wall: the parent types the Eltern-PIN right
     *  here — saves the detour through our own app. Safe since the wall
     *  itself is undismissable (BACK swallowed via OnBackInvokedCallback,
     *  the re-check loop ignores the keyboard); wrong PINs feed the shared
     *  escalating Gate lockout and post a tamper event. */
    private fun setupProtectedPin() {
        val row = findViewById<android.widget.LinearLayout>(R.id.blockPinRow)
        val input = findViewById<android.widget.EditText>(R.id.blockPinInput)
        val button = findViewById<Button>(R.id.blockPinButton)
        val info = findViewById<TextView>(R.id.blockInfo)
        row.visibility = android.view.View.VISIBLE

        refreshLockUi(input, button, info)

        // a lockout can begin at ANY time (a wrong PIN typed two minutes
        // from now) — a once-at-onCreate ticker would never see it. This
        // ticker lives as long as the wall does and always re-enables the
        // input when the lock expires.
        scope.launch {
            var wasLocked = false
            while (isActive) {
                delay(1000)
                val locked = Gate.remainingLockMs() > 0
                if (locked || wasLocked) refreshLockUi(input, button, info)
                wasLocked = locked
            }
        }

        button.setOnClickListener {
            android.util.Log.i("WallDebug", "PIN-button click")
            checkPin(input, button, info)
        }
        input.setOnEditorActionListener { _, _, _ ->
            android.util.Log.i("WallDebug", "PIN editor action")
            checkPin(input, button, info)
            true
        }
    }

    private fun refreshLockUi(
        input: android.widget.EditText,
        button: Button,
        info: TextView,
    ) {
        val remaining = Gate.remainingLockMs()
        val locked = remaining > 0
        input.isEnabled = !locked
        button.isEnabled = !locked
        if (locked) {
            info.visibility = android.view.View.VISIBLE
            info.text = getString(R.string.gate_wall_wait, ((remaining + 999) / 1000).toInt())
        } else {
            info.visibility = android.view.View.GONE
            BudgetUi.fill(this, window.decorView)
        }
    }

    private fun checkPin(
        input: android.widget.EditText,
        button: Button,
        info: TextView,
    ) {
        if (Gate.remainingLockMs() > 0) {
            refreshLockUi(input, button, info)
            return
        }
        val pin = input.text.toString()
        if (pin.isEmpty()) return
        if (Engine.parentPinMatches(pin)) {
            Gate.reset()
            Store.settingsGraceUntil = System.currentTimeMillis() + 10 * 60_000L
            Thread {
                PbApi.postEvent("info", "Systemeinstellungen freigegeben (Eltern-PIN)")
            }.start()
            ProtectWall.dismissCover(this)
            android.util.Log.i("WallDebug", "PIN korrekt — Freigabe aktiv")
            finish()
        } else {
            android.util.Log.i("WallDebug", "PIN falsch")
            Gate.registerFail()
            input.setText("")
            refreshLockUi(input, button, info)
        }
    }

    private fun currentForegroundPackage(): String {
        return try {
            val usm = getSystemService(USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - 15_000, now)
            val ev = android.app.usage.UsageEvents.Event()
            var last = packageName
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                if (ev.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND &&
                    ev.packageName != packageName // ignore ourselves
                ) {
                    last = ev.packageName
                }
            }
            last
        } catch (t: Throwable) {
            packageName
        }
    }
}