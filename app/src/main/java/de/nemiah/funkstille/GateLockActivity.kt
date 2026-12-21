package de.nemiah.funkstille

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Full-screen parent-PIN wall launched the moment someone asks Android to
 * deactivate a Funkstille device admin. It covers the system's
 * "Deaktivieren?" confirmation dialog; without the correct PIN the dialog
 * is unreachable — pressing Home cancels it, and every new attempt relaunches
 * this wall. Wrong PINs feed the shared escalating Gate lockout.
 *
 * Correct PIN → grace window (see adminGraceUntil) + programmatic removal,
 * so the Settings flow can proceed for the legitimate parent.
 */
class GateLockActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var adminClassName: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_gate_lock)
        applyImeInsetPadding(findViewById(R.id.gateWallRoot))

        adminClassName = intent.getStringExtra("admin_class")

        val input = findViewById<EditText>(R.id.gateWallInput)
        val button = findViewById<Button>(R.id.gateWallButton)
        val info = findViewById<TextView>(R.id.gateWallInfo)

        button.setOnClickListener {
            val remaining = Gate.remainingLockMs()
            if (remaining > 0) {
                info.text = getString(R.string.gate_wall_wait, ((remaining + 999) / 1000).toInt())
                return@setOnClickListener
            }
            val pin = input.text.toString()
            if (pin.isEmpty()) return@setOnClickListener
            if (Engine.parentPinMatches(pin)) {
                Gate.reset()
                releaseAdmin()
            } else {
                val lockMs = Gate.registerFail()
                input.setText("")
                info.text = getString(R.string.gate_wall_wait, (lockMs / 1000).toInt())
            }
        }

        // live countdown while locked out
        scope.launch {
            while (isActive) {
                val remaining = Gate.remainingLockMs()
                val enabled = remaining <= 0
                button.isEnabled = enabled
                input.isEnabled = enabled
                if (!enabled) {
                    info.text = getString(R.string.gate_wall_wait, ((remaining + 999) / 1000).toInt())
                }
                delay(1000)
            }
        }
    }

    private fun releaseAdmin() {
        // grace window so the parent can also finish the Settings-side
        // confirmation without meeting this wall again
        Store.adminGraceUntil = System.currentTimeMillis() + 60_000
        try {
            val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val cls = Class.forName(adminClassName ?: KidDeviceAdminReceiver::class.java.name)
            @Suppress("DEPRECATION")
            dpm.removeActiveAdmin(ComponentName(this, cls))
        } catch (_: Throwable) {
        }
        Thread {
            PbApi.postEvent("info", "Geräteschutz von einem Elternteil deaktiviert")
        }.start()
        Toast.makeText(this, R.string.gate_released_toast, Toast.LENGTH_SHORT).show()
        finish()
    }

    /** The confirm dialog behind must stay unreachable — back does nothing. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // swallowed on purpose
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
