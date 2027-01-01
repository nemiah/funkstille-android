package de.nemiah.funkstille

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageStatsManager
import android.app.usage.UsageEvents
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The heart of the kid app: foreground service with three loops —
 *
 *  WATCHER  (2 s)    foreground watcher: decide/overlay/warnings/time counting
 *  COMMANDS (45 s)   poll console commands (lock/unlock/pause/grant/sync/ping)
 *  SYNC     (5 min)  heartbeat, policy pull, grants pull, usage upload
 *
 * All local — enforcement never depends on connectivity.
 */
class SyncService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var sseClient: okhttp3.OkHttpClient
    @Volatile
    private var sseCall: okhttp3.Call? = null

    // command ids already executed in THIS process — see processCommands
    private val doneCommandIds =
        java.util.Collections.synchronizedSet(HashSet<String>())

    @Volatile
    private var loopsRunning = false
    private var lastNotificationText: String? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        Engine.loadCounters()
        sseClient = okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS) // SSE: no read timeout
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // stop-ring action from the notification's shade button — the
        // foreground service must start normally on other intents
        if (intent?.action == ACTION_STOP_RING) {
            // the pending intent uses getForegroundService: even when the
            // service is somehow dead, the system demands startForeground
            try {
                startForeground(
                    NOTIF_ID,
                    buildNotification(statusText()),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } catch (_: Throwable) {
                // already foreground (normal case) or A14+ grants quirks —
                // the stop must work regardless
            }
            if (Ringer.isRinging()) {
                Ringer.stop()
                Thread { PbApi.postEvent("ring", "Klingeln beendet (Benachrichtigung)") }.start()
                updateNotification()
            }
            return START_STICKY
        }

        val notification = buildNotification(statusText())
        if (Build.VERSION.SDK_INT >= 34) {
            // Android 14+: location access from a FGS requires the location type —
            // we include it whenever the parent granted location permission.
            // Restarting from the BACKGROUND (e.g. after a force-stop caught by the
            // WorkManager watchdog) is not an "eligible state" for a location FGS
            // start — fall back to specialUse only instead of crashing.
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (Locator.hasPermission(this)) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            try {
                startForeground(NOTIF_ID, notification, types)
            } catch (_: SecurityException) {
                try {
                    startForeground(
                        NOTIF_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                } catch (_: Throwable) {
                    // even the fallback failed — run unattached rather than crash-loop
                }
            }
        } else {
            startForeground(NOTIF_ID, notification)
        }

        if (!Store.isPaired) {
            stopSelf()
            return START_NOT_STICKY
        }

        OwnerProvisioner.apply(this)

        if (intent?.action != ACTION_LOOPS_ONLY) {
            scope.launch {
                try {
                    processCommands() // immediate catch-up of pending commands
                    syncOnce()
                } catch (t: Throwable) {
                    Log.w(TAG, "startup sync failed", t)
                }
            }
        }
        startLoops()
        return START_STICKY
    }

    /** Most recent foreground package from usage events, ignoring our own
     *  windows. Used to prime the watcher state after a process restart,
     *  when no window-change event has fired yet — a kid sitting in the
     *  same 20-minute video produces NO fresh event, so a short window
     *  would leave the revived engine blind until the next app switch.
     *  Hence: replay a long window with resume/pause semantics and arrive
     *  at the foreground that is most likely on top right NOW. */
    private fun primeFg(): String? = try {
        val usm = getSystemService(USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
        val events = usm.queryEvents(System.currentTimeMillis() - 30 * 60_000L, System.currentTimeMillis())
        val ev = android.app.usage.UsageEvents.Event()
        var top: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            val pkg = ev.packageName ?: continue
            when (ev.eventType) {
                android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                    if (pkg != packageName && pkg != "com.android.systemui") top = pkg
                }
                // a later pause of the same package closes it — the next
                // resume wins, so ancient resumes never resurrect dead apps
                android.app.usage.UsageEvents.Event.MOVE_TO_BACKGROUND -> {
                    if (top != null && (pkg == top || pkg == packageName || pkg == "com.android.systemui")) {
                        if (pkg == top) top = null
                    }
                }
            }
        }
        top
    } catch (_: Throwable) {
        null
    }

    private fun startLoops() {        if (loopsRunning) return
        loopsRunning = true

        // foreground watcher
        scope.launch {
            Log.i(TAG, "watcher loop started")
            var stickyFg: String? = null
            var lastQuery = System.currentTimeMillis()
            var overlayShownFor: String? = null
            var lastOverlayAt = 0L
            var lastEventFor: String? = null
            var lastEventAt = 0L
            var lastTickAt = System.currentTimeMillis()
            var lastReportedCurrentApp: String? = null
            var lastPrimeAt = 0L
            var lastSourceLog = 0L
            var lastTileRefresh = 0L
            // screen budget must only burn while the display is actually
            // on — with the screen off (Dozing/AOD) the a11y service keeps
            // reporting the last foreground app and an unattended music
            // app would drain the screen budget all night
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager

            while (isActive) {
                try {
                    Engine.loadCounters() // handles day rollover
                    val now = System.currentTimeMillis()
                    if (now - lastSourceLog > 30_000) {
                        lastSourceLog = now
                        Log.i(TAG, "fg source: a11y=${ForegroundState.serviceConnected}")
                    }

                    // pause expiry sweep — clear and report once
                    if (Store.pauseUntilMs in 1 until now) {
                        Store.pauseUntilMs = 0
                        Thread {
                            PbApi.reportPauseState(null)
                            PbApi.postEvent("unpaused", "Pause abgelaufen")
                        }.start()
                        updateNotification()
                    }

                    // quick-settings tile + home-screen widget: nudge both
                    // when a value may have flipped — each helper checks
                    // cheaply and no-ops when unplaced/unchanged
                    if (now - lastTileRefresh > 30_000) {
                        lastTileRefresh = now
                        BudgetTileService.requestRefresh(this@SyncService)
                        BudgetWidget.refreshIfChanged(this@SyncService)
                        BudgetBadge.update(
                            this@SyncService,
                            Engine.screenRemainingMin().coerceAtLeast(0),
                            Engine.musicRemainingMin(),
                        )
                    }

                    val delta = (now - lastTickAt).coerceIn(0, 10_000)
                    lastTickAt = now

                    // foreground source 1 (reliable): accessibility service
                    // foreground source 2 (fallback): usage-events sticky tracking
                    if (!ForegroundState.serviceConnected) {                        var processed = 0
                        try {
                            val usm = getSystemService(USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
                            val events = usm.queryEvents(lastQuery - 1_000, now)
                            val ev = android.app.usage.UsageEvents.Event()
                            while (events.hasNextEvent()) {
                                events.getNextEvent(ev)
                                processed++
                                if (ev.packageName == packageName) continue // our own overlays
                                if (ev.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) {
                                    stickyFg = ev.packageName
                                } else if (ev.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_BACKGROUND &&
                                    ev.packageName == stickyFg
                                ) {
                                    stickyFg = null
                                }
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "usage poll failed", t)
                        }
                    }
                    lastQuery = now

                    // a11y is the live source — but right after a process
                    // revival it can be CONNECTED while still silent (the
                    // kid sits in the same video, no window change). Then
                    // the primed/replayed sticky state must fill the gap,
                    // or the engine stays blind until the next app switch.
                    val fg = ForegroundState.packageName ?: stickyFg

                    // after a process restart the accessibility state stays
                    // empty until the next window change — prime the sticky
                    // foreground from usage events so an app that is already
                    // in front during the restart is still evaluated
                    if (fg == null && now - lastPrimeAt > 10_000) {
                        lastPrimeAt = now
                        if (pm.isInteractive) {
                            primeFg()?.let { stickyFg = it }
                        }
                    }

                    // our own main screen is always allowed — a wall from a
                    // previously blocked app must never linger over it. The
                    // resumed flag is load-bearing: while the gate dialog is
                    // open, a11y latches SYSTEM packages (keyboard/autofill),
                    // so fg alone would keep the wall glued over the PIN row
                    if (fg != null && (fg == packageName || MainActivity.resumed)) {
                        dismissOverlay()
                        ProtectWall.dismissCover(this@SyncService)
                        overlayShownFor = null
                    }

                    // report app switches for the console (throttled)
                    if (fg != lastReportedCurrentApp) {
                        lastReportedCurrentApp = fg
                        Thread { PbApi.reportCurrentApp(fg) }.start()
                    }

                    if (fg != null && fg != packageName) {
                        val decision = Engine.decide(this@SyncService, fg)
                        Log.i(TAG, "watcher: fg=$fg -> ${if (decision.allowed) "allowed" else "BLOCKED(${decision.reason})"}")
                        if (decision.allowed) {
                            dismissOverlay()
                            ProtectWall.dismissCover(this@SyncService) // instant-wall leftovers
                            val rule = currentRule(fg)
                            if (pm.isInteractive && // display off → music keeps playing but never burns screen budget
                                !Engine.paused() &&
                                !Engine.isCritical(this@SyncService, fg) && // home screen / dialer never burn budget
                                (rule == "restricted" || rule == "screen" || rule == "both")
                            ) {
                                Engine.tickScreen(delta)
                                CounterReporter.maybeReport(this@SyncService)
                            }
                            overlayShownFor = null
                        } else {
                            // relaunch guard: a protected wall that is merely
                            // ALIVE (backgrounded via HOME) must not block the
                            // relaunch — Nothing OS fires no a11y event when
                            // the kid resumes the Settings task from Recents
                            val wallUp =
                                decision.reason == "protected" &&
                                    BlockOverlayActivity.protectedWallVisible
                            if (!wallUp && (fg != overlayShownFor || now - lastOverlayAt > 12_000)) {
                                overlayShownFor = fg
                                lastOverlayAt = now
                                showBlockOverlay(fg, decision)
                            }
                            // throttled audit event
                            val eventKey = "$fg/${decision.reason}"
                            if (eventKey != lastEventFor || now - lastEventAt > 60_000) {
                                lastEventFor = eventKey
                                lastEventAt = now
                                PbApi.postEvent(
                                    "app_blocked",
                                    "$fg — ${decision.reason} ${decision.blockName ?: ""}".trim(),
                                )
                            }
                        }
                    }

                    Engine.warnIfNeeded()?.let { WarnNotifier.notify(this@SyncService, it) }

                    updateNotification()
                } catch (t: Throwable) {
                    Log.w(TAG, "watcher error", t)
                }
                delay(2_000)
            }
        }

        // command poll (fallback — SSE is the primary path)
        scope.launch {
            while (isActive) {
                delay(5 * 60 * 1000)
                try {
                    processCommands()
                } catch (t: Throwable) {
                    Log.w(TAG, "command poll failed", t)
                }
            }
        }

        // SSE realtime command channel
        scope.launch {
            while (isActive) {
                try {
                    sseOnce()
                } catch (t: Throwable) {
                    Log.w(TAG, "sse loop error", t)
                }
                if (!isActive) break
                delay(10_000) // reconnect backoff
            }
        }

        // sync + heartbeat
        scope.launch {
            while (isActive) {
                delay(5 * 60 * 1000)
                try {
                    syncOnce()
                } catch (t: Throwable) {
                    Log.w(TAG, "sync failed", t)
                }
            }
        }
    }

    // ------------------------------------------------------------------

    private fun currentRule(pkg: String): String {
        val p = Policy.cached() ?: return "available"
        val rules = p.raw.optJSONObject("app_rules") ?: return "available"
        return Engine.ruleFor(pkg, rules)
    }

    // ------------------------------------------------------------------
    // Block UI: full-screen window overlay (SYSTEM_ALERT_WINDOW) — the
    // deterministic path, immune to background-activity-launch rules.
    // Activity-based overlay is the good-faith fallback when the user
    // hasn't granted draw-over-apps yet.
    // ------------------------------------------------------------------

    private var overlayView: android.view.View? = null

    private fun showBlockOverlay(pkg: String, decision: Engine.Decision) {
        // the protected-surface wall needs a PIN input and its instant SAW
        // cover — one code path: ProtectWall (cover + focusable activity)
        if (decision.reason == "protected") {
            ProtectWall.show(this, pkg)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            startOverlayActivity(pkg, decision)
            return
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.post {
            try {
                if (overlayView != null) return@post
                val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
                val view = android.view.LayoutInflater.from(this).inflate(R.layout.activity_block, null)
                fillBlockUi(view, decision)
                val params = android.view.WindowManager.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        or android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    android.graphics.PixelFormat.TRANSLUCENT,
                )
                wm.addView(view, params)
                overlayView = view
                Log.i(TAG, "window overlay shown (pkg=$pkg ${decision.reason})")
            } catch (t: Throwable) {
                Log.e(TAG, "window overlay failed: ${t.message}")
            }
        }
    }

    private fun dismissOverlay() {
        if (overlayView == null) return
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.post {
            try {
                val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
                overlayView?.let { wm.removeView(it) }
            } catch (_: Throwable) {
            }
            overlayView = null
        }
    }

    private fun fillBlockUi(view: android.view.View, decision: Engine.Decision) {
        val title = view.findViewById<android.widget.TextView>(R.id.blockTitle)
        val subtitle = view.findViewById<android.widget.TextView>(R.id.blockSubtitle)
        val info = view.findViewById<android.widget.TextView>(R.id.blockInfo)

        val p = Policy.cached()
        when (decision.reason) {
            "block" -> {
                val b = Engine.activeBlock()
                title.text = getString(R.string.block_title_time, decision.blockName ?: b?.name ?: "")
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
                view.findViewById<android.widget.LinearLayout>(R.id.blockHintBox)?.visibility =
                    android.view.View.VISIBLE
            }
        }
        info.text = ""
        info.visibility = android.view.View.GONE
        Engine.loadCounters()
        BudgetUi.fill(this, view)
    }

    private fun startOverlayActivity(pkg: String, decision: Engine.Decision) {
        val intent = Intent(this, BlockOverlayActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            .putExtra("reason", decision.reason)
            .putExtra("block", decision.blockName)
            .putExtra("pkg", pkg)
        try {
            Log.i(TAG, "overlay launch for $pkg (${decision.reason})")
            startActivity(intent)
            Log.i(TAG, "overlay launch returned without exception")
        } catch (t: Throwable) {
            Log.e(TAG, "could not start overlay: ${t.message}")
        }
    }

    private fun statusText(): String {
        Engine.loadCounters()
        // a dead pairing token outranks every other status: without it no
        // grants, commands or reports arrive — the carrier must show it
        if (Store.lastAuthFailAt > 0) {
            return getString(R.string.notif_auth_expired)
        }
        // backend/app version mismatch is equally fundamental
        if (Store.apiIssue.isNotEmpty()) {
            return getString(
                if (Store.apiIssue == "app-old") R.string.notif_app_old else R.string.notif_server_old,
            )
        }
        val block = Engine.activeBlock()
        return buildString {
            if (Store.remoteLocked) {
                append(getString(R.string.notif_locked))
            } else if (Engine.paused()) {
                append(getString(R.string.notif_paused, Engine.pauseLeftMin()))
            } else if (block != null) {
                append(getString(R.string.notif_block_until, block.name, block.endHHmm))
            } else {
                append(getString(R.string.notif_screen_left, Engine.screenRemainingMin().coerceAtLeast(0)))
                val music = Engine.musicRemainingMin()
                if (music != Int.MAX_VALUE) {
                    append(getString(R.string.notif_music_left, music.coerceAtLeast(0)))
                }
            }
            // a hours-long silence means stale numbers — warn on the tile
            val last = Store.lastOkAt
            if (last > 0 && System.currentTimeMillis() - last > 60 * 60_000L) {
                append(" · ").append(getString(R.string.notif_no_contact))
            }
            // settings-grace countdown: the open window was invisible state —
            // the parent should SEE how long settings stay unlocked
            val graceLeftMin =
                (Store.settingsGraceUntil - System.currentTimeMillis()) / 60_000
            if (graceLeftMin > 0) {
                append(" ")
                append(getString(R.string.notif_settings_grace, graceLeftMin + 1))
            }
        }
    }

    private fun updateNotification() {
        val text = statusText()
        if (text == lastNotificationText) return
        lastNotificationText = text
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // SSE realtime: commands arrive within ~1 s instead of up to 45 s polling
    // ------------------------------------------------------------------

    private suspend fun sseOnce() = withContext(Dispatchers.IO) {
        val token = Store.token ?: return@withContext
        val req = okhttp3.Request.Builder()
            .url("${Store.BASE_URL}/api/realtime")
            .header("Accept", "text/event-stream")
            .header("Authorization", token)
            .build()

        val call = sseClient.newCall(req)
        sseCall = call
        call.execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "sse connect failed: ${resp.code}")
                if (resp.code == 401 || resp.code == 403) Store.noteAuthFail()
                return@withContext
            }
            Store.noteAuthOk()
            Log.i(TAG, "sse connected")
            val source = resp.body?.source() ?: return@withContext
            val started = System.currentTimeMillis()
            val dataBuf = StringBuilder()
            var eventSeen = ""

            while (isActive) {
                val line = try {
                    source.readUtf8Line() ?: break // stream ended
                } catch (t: Throwable) {
                    break
                }
                when {
                    line.startsWith("event:") -> eventSeen = line.substring(6).trim()
                    line.startsWith("data:") -> dataBuf.append(line.substring(5).trim())
                    line.isEmpty() -> {
                        if (dataBuf.isNotEmpty()) {
                            handleSseData(dataBuf.toString())
                            dataBuf.setLength(0)
                        }
                    }
                }
                // the server caps realtime connections at ~30 min — reconnect first
                if (System.currentTimeMillis() - started > 25 * 60_000) break
            }
        }
    }

    private fun handleSseData(data: String) {
        val obj = try {
            org.json.JSONObject(data)
        } catch (t: Throwable) {
            return
        }

        if (obj.has("clientId") && !obj.has("action")) {
            // PB_CONNECT — (re)subscribe our command topic
            val ok = PbApi.subscribeCommands(obj.getString("clientId"))
            Log.i(TAG, "sse subscribed: $ok")
            return
        }

        if (obj.has("action") && obj.has("record")) {
            val rec = obj.optJSONObject("record") ?: return
            when (rec.optString("collectionName")) {
                "commands" -> {
                    Log.i(TAG, "sse command event: ${rec.optString("type")} (${obj.optString("action")})")
                    scope.launch {
                        try {
                            processCommands()
                        } catch (t: Throwable) {
                            Log.w(TAG, "sse-triggered command processing failed", t)
                        }
                    }
                }
                "policies" -> {
                    Log.i(TAG, "sse policy event (version ${rec.optLong("version")})")
                    scope.launch {
                        try {
                            PbApi.fetchPolicy()?.let { Store.policyJson = it.toString() }
                            Engine.loadCounters()
                            updateNotification()
                        } catch (t: Throwable) {
                            Log.w(TAG, "sse-triggered policy refresh failed", t)
                        }
                    }
                }
                "time_grants" -> {
                    Log.i(TAG, "sse grant event: ${rec.optInt("minutes")} ${rec.optString("target")}")
                    scope.launch {
                        try {
                            refreshGrants()
                            updateNotification()
                        } catch (t: Throwable) {
                            Log.w(TAG, "sse-triggered grant refresh failed", t)
                        }
                    }
                }
            }
        }
    }

    /** Pull today's grant sums into the engine (server-authoritative). */
    private suspend fun refreshGrants() = withContext(Dispatchers.IO) {
        PbApi.fetchGrants()?.let { (screen, music) ->
            Store.screenGrantedMin = screen
            Store.musicGrantedMin = music
        }
    }

    private suspend fun processCommands() = withContext(Dispatchers.IO) {
        val cmds = PbApi.pendingCommands() ?: return@withContext
        for (i in 0 until cmds.length()) {
            val cmd = cmds.optJSONObject(i) ?: continue
            val id = cmd.optString("id")
            // One command executes EXACTLY once per process: SSE (~1 s), the
            // 45 s poll and the start catch-up can all fetch the same rows
            // while the 'done' patch is still in flight — every duplicate
            // re-ran the toggle. 2027-01-01: one queued Klingeln press
            // became 12 overlapping ring() calls and an unstoppable alarm.
            if (id.isNotEmpty() && !doneCommandIds.add(id)) continue
            val payload = cmd.optJSONObject("payload")
            when (cmd.optString("type")) {
                "sync" -> try { syncOnce() } catch (_: Throwable) {}
                "ping" -> {
                    val fix = Locator.fetchOne(applicationContext)
                    if (fix != null) {
                        PbApi.postLocation(fix)
                        PbApi.postEvent("ping", "Standort übermittelt (±${fix.accuracy.toInt()}m)")
                    } else {
                        PbApi.postEvent("ping", "Kein Standort verfügbar (Berechtigung prüfen)")
                    }
                }
                "ring_stop" -> {
                    // explicit stop from the console's "Klingeln beenden"
                    // button — never toggles, silences whatever runs
                    Ringer.stop()
                    PbApi.postEvent("ring", "Klingeln beendet (Konsole)")
                }
                "ring" -> {
                    // toggle: legacy console compatibility — one button sent
                    // "ring" for both directions. The new console sends
                    // ring_stop for stopping; this stays a toggle so a stale
                    // browser tab can still silence a running ring.
                    if (Ringer.isRinging()) {
                        Ringer.stop()
                        PbApi.postEvent("ring", "Klingeln beendet (Konsole)")
                    } else {
                        Ringer.ring(applicationContext)
                        PbApi.postEvent("ring", "Klingelton gestartet (30 s)")
                    }
                }
                "lock" -> {
                    Store.remoteLocked = true
                    PbApi.postEvent("locked", "Gerät von der Konsole gesperrt")
                    updateNotification()
                }
                "unlock" -> {
                    Store.remoteLocked = false
                    // an unlock must free the device NOW — so it also
                    // suspends a running time window until it would have
                    // naturally ended (bedtime windows etc.)
                    val window = Engine.runningWindow()
                    if (window != null) {
                        Store.blockGraceUntilMs = window.endMs
                        PbApi.postEvent(
                            "unlocked",
                            "Gerät entsperrt — Zeitfenster „${window.name}“ bis ${window.endHHmm} ausgesetzt",
                        )
                    } else {
                        PbApi.postEvent("unlocked", "Gerät entsperrt")
                    }
                    updateNotification()
                }
                "pause" -> {
                    val minutes = payload?.optInt("minutes", 15) ?: 15
                    if (Engine.paused()) {
                        // toggle off
                        Store.pauseUntilMs = 0
                        Thread { PbApi.reportPauseState(null) }.start()
                        PbApi.postEvent("unpaused", "Pause beendet (Konsole)")
                    } else {
                        Store.pauseUntilMs = System.currentTimeMillis() + minutes * 60_000L
                        Thread { PbApi.reportPauseState(Store.pauseUntilMs) }.start()
                        PbApi.postEvent("paused", "Funkstille für $minutes Minuten pausiert (Konsole)")
                    }
                    updateNotification()
                }
                "grant_time" -> {
                    val minutes = payload?.optInt("minutes", 0) ?: 0
                    val target = payload?.optString("target", "screen")
                    if (minutes > 0) {
                        if (target == "music") {
                            Store.musicGrantedMin += minutes
                        } else {
                            Store.screenGrantedMin += minutes
                        }
                        updateNotification()
                    }
                }
            }
            if (id.isNotEmpty()) {
                // ack failed (network) → un-mark so the next poll retries;
                // with the dedup guard a retry can no longer stack toggles
                if (!PbApi.commandDone(id)) doneCommandIds.remove(id)
            }
        }
    }

    // ------------------------------------------------------------------

    private suspend fun syncOnce() = withContext(Dispatchers.IO) {
        var ok = PbApi.heartbeat()
        var policyChanged = false
        // compatibility handshake first — a mismatched backend explains
        // every weirdness that follows, and belongs on the status surfaces
        Store.apiIssue = try { PbApi.apiIssue() ?: "" } catch (_: Throwable) { Store.apiIssue }
        val fetchedPolicy = PbApi.fetchPolicy()
        if (fetchedPolicy == null) {
            Log.w(TAG, "sync: policy fetch returned null (see GET log above)")
        }
        fetchedPolicy?.let {
            val oldVersion = Policy.cached()?.version ?: -1
            Store.policyJson = it.toString()
            policyChanged = (it.optLong("version", -1) != oldVersion)
            ok = true
        }
        try {
            refreshGrants()
        } catch (_: Throwable) {
        }
        // live counters for the console (screen/music minutes used today)
        try {
            PbApi.reportUsageCounters(
                (Engine.screenUsedMs / 60_000).toInt(),
                (Engine.musicUsedMs / 60_000).toInt(),
                Store.todayLocal(),
            )
        } catch (_: Throwable) {
        }
        try {
            AppCatalog.syncIfDue(applicationContext, policyChanged)
        } catch (_: Throwable) {
        }
        val reporter = UsageReporter(applicationContext)
        if (reporter.hasUsageAccess()) {
            for (row in reporter.recentDailyStats()) {
                if (PbApi.upsertUsage(row.day, row.pkg, row.minutes)) ok = true
            }
        }
        if (ok) Store.lastOkAt = System.currentTimeMillis()
        Log.i(TAG, "sync finished, ok=$ok")

        try {
            sendBroadcast(Intent(ACTION_SYNCED).setPackage(packageName))
        } catch (_: Throwable) {
        }
        updateNotification()
    }

    // ------------------------------------------------------------------

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            // no launcher badge for the always-on tile: OneUI would show a
            // permanent "1" on the app icon — the FGS duty is fulfilled by
            // the shade notification alone
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.channel_sync), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
            // reminders are one-shot and worth seeing — keep their badge
            nm.createNotificationChannel(
                NotificationChannel(WARN_CHANNEL_ID, getString(R.string.channel_warn), NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_funkstille)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    android.app.PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            // while a find-my-phone ring plays, the shade gets a stop button —
            // silencing must not require opening anything
            .setPriority(
                if (Ringer.isRinging()) {
                    NotificationCompat.PRIORITY_DEFAULT
                } else {
                    NotificationCompat.PRIORITY_LOW
                },
            )
        if (Ringer.isRinging()) {
            builder.addAction(
                0,
                getString(R.string.stop_ring),
                android.app.PendingIntent.getService(
                    this,
                    1,
                    Intent(this, SyncService::class.java).setAction(ACTION_STOP_RING),
                    android.app.PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
        return builder.build()
    }

    override fun onDestroy() {
        loopsRunning = false
        sseCall?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "SyncService"
        // _v2: channel settings are immutable after creation — the old
        // "sync" channel was born with badges on (OneUI showed a permanent
        // "1"), so the badge-less variant needs a fresh channel id
        private const val CHANNEL_ID = "sync_v2"
        private const val WARN_CHANNEL_ID = "warn"
        private const val NOTIF_ID = 1
        const val ACTION_LOOPS_ONLY = "de.nemiah.funkstille.LOOPS_ONLY"
        const val ACTION_SYNCED = "de.nemiah.funkstille.SYNCED"
        const val ACTION_STOP_RING = "de.nemiah.funkstille.STOP_RING"

        fun start(context: Context, loopsOnly: Boolean = false) {
            val intent = Intent(context, SyncService::class.java)
            if (loopsOnly) intent.action = ACTION_LOOPS_ONLY
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                Log.w(TAG, "could not start service", t)
            }
        }
    }
}

/** One-shot high-visibility reminder (time-running-out warnings). */
object WarnNotifier {
    private const val ID = 2
    fun notify(context: Context, text: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val n = NotificationCompat.Builder(context, "warn")
                .setSmallIcon(R.drawable.ic_stat_funkstille)
                .setContentTitle("Funkstille")
                .setContentText(text)
                .setAutoCancel(true)
                .setTimeoutAfter(60_000)
                .build()
            nm.notify(ID, n)
        } catch (_: Throwable) {
        }
    }
}
