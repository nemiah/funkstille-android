package de.nemiah.funkstille

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var reporter: UsageReporter
    private var gateUnlocked = false

    private lateinit var title: TextView
    private lateinit var pairBox: LinearLayout
    private lateinit var statusBox: LinearLayout
    private lateinit var setupCard: LinearLayout
    private lateinit var inputCode: EditText
    private lateinit var inputName: EditText
    private lateinit var pairError: TextView
    private lateinit var statusSync: TextView
    private lateinit var statusCounters: TextView
    private lateinit var buttonUsageAccess: Button
    private lateinit var buttonNotifAccess: Button
    private lateinit var buttonBattery: Button
    private lateinit var buttonAdmin: Button
    private lateinit var buttonCloseGate: Button
    private lateinit var setupProgress: TextView

    private val syncedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            renderState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applyImeInsetPadding(findViewById(R.id.mainRoot))
        reporter = UsageReporter(this)

        title = findViewById(R.id.title)
        pairBox = findViewById(R.id.pairBox)
        statusBox = findViewById(R.id.statusBox)
        setupCard = findViewById(R.id.setupCard)
        inputCode = findViewById(R.id.inputCode)
        inputName = findViewById(R.id.inputDeviceName)
        pairError = findViewById(R.id.pairError)
        statusSync = findViewById(R.id.statusSync)
        statusCounters = findViewById(R.id.statusCounters)
        buttonUsageAccess = findViewById(R.id.buttonUsageAccess)
        buttonNotifAccess = findViewById(R.id.buttonNotifAccess)
        buttonBattery = findViewById(R.id.buttonBattery)
        buttonAdmin = findViewById(R.id.buttonAdmin)
        buttonCloseGate = findViewById(R.id.buttonCloseGate)
        setupProgress = findViewById(R.id.setupProgress)

        findViewById<Button>(R.id.buttonPair).setOnClickListener { attemptPair() }

        // silence a find-my-phone ring straight from the app — unconditional:
        // whatever the Ringer holds must die, even in a half-torn state
        findViewById<Button>(R.id.buttonStopRing).setOnClickListener {
            val wasRinging = Ringer.isRinging()
            Ringer.stop()
            if (wasRinging) {
                Thread { PbApi.postEvent("ring", "Klingeln beendet (App)") }.start()
            }
            renderState()
        }

        // floating budget badge — shows both remaining times over every
        // app; console-configured per device via the policy (badge_visible)
        // so the kid cannot toggle it

        buttonCloseGate.setOnClickListener {
            gateUnlocked = false
            // closing the access must NOT leave a pause running — the parent
            // is done using the phone, the fences go back up right now.
            // The settings-grace belongs to the SAME basket: it once kept
            // running for up to 10 min after "close", leaving the settings
            // (and their system dialogs) openable while everyone believed
            // the gate was shut.
            if (Engine.paused()) {
                Store.pauseUntilMs = 0
                Thread {
                    PbApi.reportPauseState(null)
                    PbApi.postEvent("unpaused", "Pause beendet (Eltern-Zugang geschlossen)")
                }.start()
            }
            if (System.currentTimeMillis() < Store.settingsGraceUntil) {
                Store.settingsGraceUntil = 0L
                Thread { PbApi.postEvent("info", "Einstellungs-Freigabe beendet (Eltern-Zugang geschlossen)") }.start()
            }
            renderState()
            Toast.makeText(this, R.string.gate_closed_toast, Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.buttonSync).setOnClickListener {
            SyncService.start(this)
            Toast.makeText(this, R.string.manual_sync, Toast.LENGTH_SHORT).show()
        }
        /** Setup buttons deep-link into system Settings — which are a
         *  protected surface behind our own wall. Opening one grants a
         *  short 3-minute window so the parent can actually reach and
         *  set the toggle. */
        fun openSettingsWithGrace(intent: Intent) {
            Store.settingsGraceUntil = System.currentTimeMillis() + 3 * 60_000L
            Toast.makeText(this@MainActivity, R.string.settings_grace_short, Toast.LENGTH_SHORT).show()
            startActivity(intent)
        }

        buttonUsageAccess.setOnClickListener {
            openSettingsWithGrace(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        buttonNotifAccess.setOnClickListener {
            openSettingsWithGrace(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        buttonBattery.setOnClickListener {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, R.string.battery_ok, Toast.LENGTH_SHORT).show()
            } else {
                try {
                    openSettingsWithGrace(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(Uri.parse("package:$packageName")),
                    )
                } catch (_: Throwable) {
                }
            }
        }
        findViewById<Button>(R.id.buttonAccessibility).setOnClickListener {
            if (accEnabled()) {
                Toast.makeText(this, R.string.acc_ok, Toast.LENGTH_SHORT).show()
            } else {
                openSettingsWithGrace(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        findViewById<Button>(R.id.buttonOverlayPerm).setOnClickListener {
            if (Settings.canDrawOverlays(this)) {
                Toast.makeText(this, R.string.overlay_perm_ok, Toast.LENGTH_SHORT).show()
            } else {
                try {
                    openSettingsWithGrace(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                    )
                } catch (_: Throwable) {
                }
            }
        }
        buttonAdmin.setOnClickListener { activateAdmin() }

        // parent gate: long press on the title OR the explicit button
        title.setOnLongClickListener {
            showGateDialog()
            true
        }
        // scoped lookup would break the tablet layout (the gate button lives
        // in the header row there) — activity-wide lookup is layout-agnostic
        findViewById<Button>(R.id.buttonGate).setOnClickListener {
            showGateDialog()
        }

        // Android 13+: notification permission for the foreground service
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }

        ContextCompat.registerReceiver(
            this,
            syncedReceiver,
            IntentFilter(SyncService.ACTION_SYNCED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // keep the service alive whenever the app is opened
        if (Store.isPaired) SyncService.start(this)

        // convenience/test hook: pair from ADB, e.g.
        // adb shell am start -n de.nemiah.funkstille/.MainActivity \
        //   --es pair_code 123456 --es device_name "Pixel 8"
        if (!Store.isPaired) {
            intent?.getStringExtra("pair_code")?.takeIf { it.length == 6 && it.all { c -> c.isDigit() } }
                ?.let { code ->
                    pairNow(code, intent.getStringExtra("device_name")?.ifBlank { null } ?: "Android Gerät")
                }
        }

        // convenience/test hook: parent gate from ADB with PIN
        intent?.getStringExtra("gate_pause_minutes")?.toIntOrNull()?.let { minutes ->
            intent.getStringExtra("gate_pin")?.let { pin ->
                applyGateAction(pin, minutes)
            }
        }
    }

    /** True while OUR MainActivity is visibly resumed — a block wall over
     *  the parent gate is a bug, not protection. a11y-based foreground
     *  detection latches system packages (autofill/ext.services) while the
     *  gate dialog + keyboard are open, so the watcher needs this signal
     *  independent of the event stream. */
    companion object {
        @Volatile var resumed = false
    }

    // 1-s visibility heartbeat for the stop-ring emergency button — a ring
    // can start via console command while this activity sits in the foreground
    private val ringUi = android.os.Handler(android.os.Looper.getMainLooper())
    private val ringUiTick = object : Runnable {
        override fun run() {
            findViewById<Button>(R.id.buttonStopRing).visibility =
                if (Ringer.isRinging()) Button.VISIBLE else Button.GONE
            ringUi.postDelayed(this, 1000)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // the floating badge would float over OUR status card — gone instantly
        BudgetBadge.hide(this)
        renderState()
        // emergency stop-ring button: a ring command can land any moment —
        // while the activity is open, its visibility must track the Ringer
        // within ~1 s, not on the next watcher renderState
        ringUi.removeCallbacks(ringUiTick)
        ringUi.post(ringUiTick)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        ringUi.removeCallbacks(ringUiTick)
    }

    override fun onDestroy() {
        unregisterReceiver(syncedReceiver)
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // pairing
    // ------------------------------------------------------------------

    private fun attemptPair() {
        val code = inputCode.text.toString().trim()
        val name = inputName.text.toString().trim()
        if (code.length != 6 || code.any { !it.isDigit() }) {
            pairError.text = getString(R.string.pair_code_hint)
            pairError.visibility = TextView.VISIBLE
            return
        }
        pairError.visibility = TextView.GONE
        pairNow(code, name.ifBlank { "Android Gerät" })
    }

    private fun pairNow(code: String, name: String) {
        scope.launch(Dispatchers.IO) {
            val result = PbApi.pair(code, name, Build.MODEL, "0.2")
            withContext(Dispatchers.Main) {
                if (result == null) {
                    pairError.text = getString(R.string.pair_error)
                    pairError.visibility = TextView.VISIBLE
                } else {
                    Store.token = result.token
                    Store.deviceId = result.deviceId
                    Store.deviceName = result.deviceName
                    SyncService.start(this@MainActivity)
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.toast_paired, result.deviceName),
                        Toast.LENGTH_LONG,
                    ).show()
                    renderState()
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // parent gate
    // ------------------------------------------------------------------

    private fun showGateDialog() {
        val p = Policy.cached()
        if (p == null || p.raw.optString("parent_pin_hash", "").isEmpty()) {
            Toast.makeText(this, R.string.gate_no_pin, Toast.LENGTH_LONG).show()
            return
        }

        // escalating lockout after wrong attempts (shared with GateLockActivity)
        val remainingLock = Gate.remainingLockMs()
        if (remainingLock > 0) {
            val secs = ((remainingLock + 999) / 1000).toInt()
            Toast.makeText(
                this,
                getString(R.string.gate_locked_out, secs),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }

        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = getString(R.string.gate_hint)
        }
        val wrap = LinearLayout(this).apply {
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.gate_title)
            .setView(wrap)
            .setPositiveButton(android.R.string.ok) { d, _ ->
                val pin = input.text.toString()
                if (!Engine.parentPinMatches(pin)) {
                    handleWrongPin()
                } else {
                    Gate.reset()
                    gateUnlocked = true
                    renderState()
                    showGateMenu()
                }
                d.dismiss()
            }
            .setNegativeButton(R.string.gate_cancel) { d, _ -> d.dismiss() }
            .show()
    }

    private fun handleWrongPin() {
        val lockMs = Gate.registerFail()
        Toast.makeText(
            this,
            getString(R.string.gate_locked_out, (lockMs / 1000).toInt()),
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun showGateMenu() {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val isOwner = dpm.isDeviceOwnerApp(packageName)

        var unlockIdx = -1
        var releaseIdx = -1
        var settingsIdx = -1
        val items = mutableListOf(
            getString(R.string.gate_action_pause, 5),
            getString(R.string.gate_action_pause, 15),
            getString(R.string.gate_action_pause, 30),
        )
        settingsIdx = items.size
        items.add(getString(R.string.gate_action_settings_grace))
        if (Store.remoteLocked) {
            unlockIdx = items.size
            items.add(getString(R.string.gate_action_unlock))
        }
        if (isOwner) {
            releaseIdx = items.size
            items.add(getString(R.string.gate_action_release_owner))
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.gate_title)
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    settingsIdx -> {
                        Store.settingsGraceUntil = System.currentTimeMillis() + 10 * 60_000L
                        Thread {
                            PbApi.postEvent("info", "Systemeinstellungen freigegeben (Eltern-PIN am Gerät)")
                        }.start()
                        Toast.makeText(this, R.string.gate_settings_toast, Toast.LENGTH_SHORT).show()
                    }
                    unlockIdx -> {
                        Store.remoteLocked = false
                        scope.launch(Dispatchers.IO) { PbApi.postEvent("unlocked", "Entsperrt am Gerät (Eltern-PIN)") }
                        Toast.makeText(this, R.string.gate_unlocked_toast, Toast.LENGTH_SHORT).show()
                    }
                    releaseIdx -> releaseOwner()
                    else -> {
                        val minutes = listOf(5, 15, 30)[which]
                        Store.pauseUntilMs = System.currentTimeMillis() + minutes * 60_000L
                        Thread { PbApi.reportPauseState(Store.pauseUntilMs) }.start()
                        scope.launch(Dispatchers.IO) { PbApi.postEvent("paused", "Funkstille pausiert für $minutes Min (Eltern-PIN am Gerät)") }
                        val until = SimpleDateFormat("HH:mm", Locale.getDefault())
                            .format(Date(Store.pauseUntilMs))
                        Toast.makeText(this, getString(R.string.gate_paused_toast, until), Toast.LENGTH_SHORT).show()
                    }
                }
                SyncService.start(this)
            }
            .show()
    }

    /** QA escape hatch: remove device-owner (the phone keeps working normally). */
    private fun releaseOwner() {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        AlertDialog.Builder(this)
            .setTitle(R.string.gate_action_release_owner)
            .setMessage(R.string.gate_release_owner_desc)
            .setPositiveButton(android.R.string.ok) { d, _ ->
                try {
                    dpm.clearDeviceOwnerApp(packageName)
                    scope.launch(Dispatchers.IO) { PbApi.updateProtectionTier("standard") }
                    Toast.makeText(this, R.string.gate_released_toast, Toast.LENGTH_LONG).show()
                } catch (t: Throwable) {
                    Toast.makeText(this, getString(R.string.failed_fmt, "" + t.message), Toast.LENGTH_LONG).show()
                }
                d.dismiss()
            }
            .setNegativeButton(R.string.gate_cancel) { d, _ -> d.dismiss() }
            .show()
    }

    /** Test/simple call path: verify PIN and apply pause in one step. */
    private fun applyGateAction(pin: String, pauseMinutes: Int) {
        if (!Engine.parentPinMatches(pin)) {
            Toast.makeText(this, R.string.gate_wrong_pin, Toast.LENGTH_SHORT).show()
            return
        }
        Store.pauseUntilMs = System.currentTimeMillis() + pauseMinutes * 60_000L
        Thread { PbApi.reportPauseState(Store.pauseUntilMs) }.start()
        scope.launch(Dispatchers.IO) { PbApi.postEvent("paused", "Funkstille pausiert für $pauseMinutes Min (Test-Gate)") }
        Toast.makeText(this, getString(R.string.gate_paused_toast, "$pauseMinutes Min"), Toast.LENGTH_SHORT).show()
        SyncService.start(this)
    }

    // ------------------------------------------------------------------
    // device admin
    // ------------------------------------------------------------------

    private fun activateAdmin() {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val primary = ComponentName(this, KidDeviceAdminReceiver::class.java)
        val backup = ComponentName(this, BackupAdminReceiver::class.java)
        if (dpm.isAdminActive(primary) && dpm.isAdminActive(backup)) {
            Toast.makeText(this, R.string.admin_ok, Toast.LENGTH_SHORT).show()
            if (dpm.isDeviceOwnerApp(packageName)) {
                Store.remoteLocked = Store.remoteLocked // touch: keep state; owner tier active
                Toast.makeText(this, "🔒 Locked-down (Device Owner) " + getString(R.string.generic_active), Toast.LENGTH_LONG).show()
            }
            return
        }
        // chain: first the primary, then the backup — one dialog per button press
        val next = if (!dpm.isAdminActive(primary)) primary else backup
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, next)
            .putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                getString(R.string.admin_add_explanation),
            )
        // the admin screen lives in system Settings too — grant the short
        // window so the activation dialog is not walled away
        Store.settingsGraceUntil = System.currentTimeMillis() + 3 * 60_000L
        Toast.makeText(this, R.string.settings_grace_short, Toast.LENGTH_SHORT).show()
        startActivity(intent)
    }

    // ------------------------------------------------------------------

    private fun renderState() {
        val paired = Store.isPaired
        pairBox.visibility = if (paired) LinearLayout.GONE else LinearLayout.VISIBLE
        statusBox.visibility = if (paired) LinearLayout.VISIBLE else LinearLayout.GONE

        // the stop-ring button is emergency UI: it only exists while ringing
        findViewById<Button>(R.id.buttonStopRing).visibility =
            if (Ringer.isRinging()) Button.VISIBLE else Button.GONE

        // management UI: only before pairing (initial setup, parent in hand)
        // or after a successful Eltern-PIN gate. The kid sees status only.
        val showManagement = !paired || gateUnlocked
        setupCard.visibility = if (showManagement) LinearLayout.VISIBLE else LinearLayout.GONE
        findViewById<Button>(R.id.buttonSync).visibility =
            if (showManagement) Button.VISIBLE else Button.GONE
        // the close button exists only in the unlocked, paired state
        buttonCloseGate.visibility =
            if (paired && gateUnlocked) Button.VISIBLE else Button.GONE
        // and the open button would be redundant next to it
        findViewById<Button>(R.id.buttonGate).visibility =
            if (paired && gateUnlocked) Button.GONE else Button.VISIBLE

        // ---------- protection checklist: the ✅/⚠️ symbol carries the
        // status (buttons keep the standard color like every other button)
        fun statusBtn(btn: Button, ok: Boolean, okLabel: Int, todoLabel: Int) {
            btn.text = if (ok) "✅ ${getString(okLabel)}" else "⚠️ ${getString(todoLabel)}"
        }

        val usageOk = reporter.hasUsageAccess()
        statusBtn(buttonUsageAccess, usageOk, R.string.usage_access_ok, R.string.usage_access_button)

        val notifOk = notifListenerEnabled()
        statusBtn(buttonNotifAccess, notifOk, R.string.notif_access_ok, R.string.notif_access_button)

        val accOk = accEnabled()
        statusBtn(
            findViewById(R.id.buttonAccessibility),
            accOk,
            R.string.acc_ok,
            R.string.acc_button,
        )

        val overlayOk = Settings.canDrawOverlays(this)
        statusBtn(
            findViewById(R.id.buttonOverlayPerm),
            overlayOk,
            R.string.overlay_perm_ok,
            R.string.overlay_perm_button,
        )

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        // OneUI kills Funkstille even while the AOSP whitelist says "fine" —
        // surface the honest kill tally instead of the lying green checkmark
        val killsToday = Store.processDeathsToday()
        if (batteryOk && killsToday >= 2) {
            buttonBattery.text = getString(R.string.battery_kill_warn, killsToday)
        } else {
            statusBtn(buttonBattery, batteryOk, R.string.battery_ok, R.string.battery_button)
        }

        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val adminActive =
            dpm.isAdminActive(ComponentName(this, KidDeviceAdminReceiver::class.java)) &&
                dpm.isAdminActive(ComponentName(this, BackupAdminReceiver::class.java))
        statusBtn(buttonAdmin, adminActive, R.string.admin_ok, R.string.admin_button)

        val doneCount = listOf(usageOk, notifOk, accOk, overlayOk, batteryOk, adminActive).count { it }
        setupProgress.text = getString(R.string.setup_progress, doneCount, 6)
        // the summary line has no symbol — its color IS the signal
        setupProgress.setTextColor(
            if (doneCount == 6) 0xFF4ADE80.toInt() else 0xFFFBBF24.toInt(),
        )

        if (!paired) return
        val policy = Policy.cached()
        if (policy != null) {
            findViewById<TextView>(R.id.budgetCaptionScreen).text =
                getString(R.string.budget_per_day_fmt, policy.screenMinutes)
            findViewById<TextView>(R.id.budgetCaptionMusic).text =
                getString(R.string.budget_per_day_fmt, policy.musicMinutes)
        } else {
            findViewById<TextView>(R.id.budgetCaptionScreen).text = getString(R.string.policy_not_synced)
            findViewById<TextView>(R.id.budgetCaptionMusic).text = ""
        }

        Engine.loadCounters()
        BudgetUi.fill(this, findViewById(R.id.statusBox))
        // the counters line only appears during a pause — budgets live in the
        // bars now (screen green, music blue)
        statusCounters.visibility = if (Engine.paused()) TextView.VISIBLE else TextView.GONE
        statusCounters.text =
            if (Engine.paused()) {
                getString(R.string.status_paused_suffix, Engine.pauseLeftMin()).trim()
            } else {
                ""
            }

        val last = Store.lastOkAt
        // connection health is part of the status: a dead token or a long
        // silence must be VISIBLE on the device, not just in logcat
        val authDead = Store.lastAuthFailAt > 0
        val stale = last > 0 && System.currentTimeMillis() - last > 30 * 60_000L
        statusSync.text = when {
            authDead -> getString(R.string.sync_auth_expired)
            Store.apiIssue == "app-old" -> getString(R.string.sync_app_old)
            Store.apiIssue == "server-old" -> getString(R.string.sync_server_old)
            stale -> getString(
                R.string.sync_stale,
                SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(last)),
            )
            last > 0 -> getString(R.string.last_sync, SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(last)))
            else -> getString(R.string.syncing)
        }
        statusSync.setTextColor(
            when {
                authDead || stale || Store.apiIssue.isNotEmpty() -> 0xFFFBBF24.toInt() // amber — same warn color as the checklist
                else -> 0xFFE5E7EB.toInt()
            },
        )
    }

    private fun notifListenerEnabled(): Boolean {
        // entries are "package/class" pairs — equals() against the bare
        // package name NEVER matched, so the checklist always showed ⚠️
        // even while the listener was working
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return flat.split(":").any { it.contains(packageName, ignoreCase = true) }
    }

    private fun accEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return flat.split(":").any { it.contains(packageName, ignoreCase = true) }
    }
}
