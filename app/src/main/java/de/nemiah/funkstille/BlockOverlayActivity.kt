package de.nemiah.funkstille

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
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var reason = "block"
    private var blockName: String? = null
    private var targetPkg: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_block)

        reason = intent.getStringExtra("reason") ?: "block"
        blockName = intent.getStringExtra("block")
        targetPkg = intent.getStringExtra("pkg") ?: ""
        if (reason == "protected") protectedWallUp = true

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
            }
            "remote_lock" -> {
                title.text = getString(R.string.block_title_remote)
                subtitle.text = getString(R.string.block_subtitle_remote)
            }
            "protected" -> {
                title.text = getString(R.string.protect_title)
                subtitle.text = getString(R.string.protect_subtitle)
                setupProtectedPin()
            }
            else -> {
                title.text = getString(R.string.block_title_time, "")
                subtitle.text = ""
            }
        }

        info.text = getString(
            R.string.block_info,
            Engine.screenRemainingMin().coerceAtLeast(0),
            Engine.musicRemainingMin().coerceAtLeast(0),
        )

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
                if (fgNow == null || fgNow == packageName) continue
                if (fgNow != targetPkg) targetPkg = fgNow
                val decision = Engine.decide(this@BlockOverlayActivity, targetPkg)
                if (decision.allowed) {
                    finish()
                    break
                }
            }
        }
    }

    /** PIN row on the protected-surface wall: correct Eltern-PIN opens a
     *  10-minute grace window (parent is holding the phone); wrong PINs use
     *  the shared escalating Gate lockout. */
    private fun setupProtectedPin() {
        val row = findViewById<android.widget.LinearLayout>(R.id.blockPinRow)
        val input = findViewById<android.widget.EditText>(R.id.blockPinInput)
        val info = findViewById<TextView>(R.id.blockInfo)
        row.visibility = android.view.View.VISIBLE

        findViewById<Button>(R.id.blockPinButton).setOnClickListener {
            val remaining = Gate.remainingLockMs()
            if (remaining > 0) {
                info.text = getString(R.string.gate_wall_wait, ((remaining + 999) / 1000).toInt())
                return@setOnClickListener
            }
            val pin = input.text.toString()
            if (pin.isEmpty()) return@setOnClickListener
            if (Engine.parentPinMatches(pin)) {
                Gate.reset()
                Store.settingsGraceUntil = System.currentTimeMillis() + 10 * 60_000L
                Thread {
                    PbApi.postEvent("info", "Systemeinstellungen freigegeben (Eltern-PIN)")
                }.start()
                finish()
            } else {
                val lockMs = Gate.registerFail()
                input.setText("")
                info.text = getString(R.string.gate_wall_wait, (lockMs / 1000).toInt())
            }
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

    override fun onDestroy() {
        if (reason == "protected") protectedWallUp = false
        scope.cancel()
        super.onDestroy()
    }
}
