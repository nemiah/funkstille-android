package de.nemiah.funkstille

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * The enforcement engine. Everything is computed LOCALLY from the cached
 * policy + local day counters, so enforcement works offline and survives
 * server outages. The server is sync + audit, never the enforcer.
 *
 * Rule scope per app (policy.app_rules, package -> rule):
 *   "blocked"    — never usable (list: always blocked)
 *   "available"  — exempt from timers; only blocks with include_available hit it
 *   "restricted" — subject to screen timer + all time blocks
 *   "screen"     — screen timer + blocks (video apps)
 *   "music"      — music timer; paused when a block has music_allowed=false
 *   "both"       — foreground burns screen timer, playback burns music timer
 * Unknown apps fall back to app_rules["*"] or "restricted".
 */
object Engine {

    data class Block(
        val name: String,
        val includeAvailable: Boolean,
        val musicAllowed: Boolean,
        val endHHmm: String,
    )

    data class Decision(
        val allowed: Boolean,
        val reason: String? = null,
        val blockName: String? = null,
    )

    // ---------------------------------------------------------------
    // local day counters (persisted via Store)
    // ---------------------------------------------------------------
    @Volatile var screenUsedMs: Long = 0
    @Volatile var musicUsedMs: Long = 0
    val warned = mutableSetOf<String>()

    private fun todayKey(): String = Store.todayLocal()

    /** First counter access in a process must load persisted state —
     *  MediaWatch can tick music long before any watcher loop runs, and
     *  persistCounters() writes BOTH counters: without this guard a fresh
     *  process would silently overwrite the persisted screen usage with 0. */
    @Volatile private var countersLoadedOnce = false

    private fun ensureCountersLoaded() {
        if (!countersLoadedOnce || Store.counterDay != todayKey()) {
            countersLoadedOnce = true
            loadCounters()
        }
    }

    fun loadCounters() {
        if (Store.counterDay != todayKey()) {
            // new day — reset
            Store.counterDay = todayKey()
            Store.screenUsedMs = 0L
            Store.musicUsedMs = 0L
            Store.warnedSet = emptySet()
            // yesterday's grants must die with the day — overnight syncs can
            // fail for hours (Doze, server timeouts) while refreshGrants()
            // is server-authoritative anyway and restores today's sum on
            // the first successful sync. Without this, bonus minutes from
            // yesterday survived the midnight rollover.
            Store.screenGrantedMin = 0
            Store.musicGrantedMin = 0
            CounterReporter.invalidateTracking()
        }
        screenUsedMs = Store.screenUsedMs
        musicUsedMs = Store.musicUsedMs
        warned.clear()
        warned.addAll(Store.warnedSet)
    }

    private fun persistCounters() {
        Store.screenUsedMs = screenUsedMs
        Store.musicUsedMs = musicUsedMs
        Store.warnedSet = warned.toSet()
    }

    /** Call from the watcher loop every tick. */
    fun tickScreen(deltaMs: Long) {
        ensureCountersLoaded()
        screenUsedMs += deltaMs
        persistCounters()
    }

    fun tickMusic(deltaMs: Long) {
        ensureCountersLoaded()
        musicUsedMs += deltaMs
        persistCounters()
    }

    // ---------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------
    fun screenRemainingMin(): Int {
        val p = Policy.cached() ?: return Int.MAX_VALUE
        val usedMin = screenUsedMs / 60_000
        return (p.screenMinutes + Store.screenGrantedMin) - usedMin.toInt()
    }

    fun musicRemainingMin(): Int {
        val p = Policy.cached() ?: return Int.MAX_VALUE
        val usedMin = musicUsedMs / 60_000
        return (p.musicMinutes + Store.musicGrantedMin) - usedMin.toInt()
    }

    fun paused(): Boolean = System.currentTimeMillis() < Store.pauseUntilMs

    fun pauseLeftMin(): Long = ((Store.pauseUntilMs - System.currentTimeMillis()) / 60_000).coerceAtLeast(0)

    /** rule string for a package, or null when unclassified and policy empty. */
    fun ruleFor(pkg: String, rules: JSONObject): String {
        if (rules.has(pkg)) return rules.optString(pkg, "restricted")
        if (rules.has("*")) return rules.optString("*", "restricted")
        return if (rules.length() == 0) "available" else "restricted"
    }

    /** raw lookup of the schedule entry currently in effect (no grace) */
    private fun matchBlockJSON(now: Calendar): JSONObject? {
        val p = Policy.cached() ?: return null
        val blocks = p.raw.optJSONArray("time_blocks") ?: return null
        val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val dayOfWeek = (now.get(Calendar.DAY_OF_WEEK) + 5) % 7 // Monday=0

        for (i in 0 until blocks.length()) {
            val b = blocks.optJSONObject(i) ?: continue
            val days = b.optJSONArray("days") ?: continue
            var dayMatch = false
            for (d in 0 until days.length()) if (days.optInt(d, -1) == dayOfWeek) dayMatch = true
            if (!dayMatch) continue

            val start = parseHHmm(b.optString("start", "00:00"))
            val end = parseHHmm(b.optString("end", "00:00"))
            val inWindow = if (start <= end) {
                nowMinutes in start until end
            } else {
                nowMinutes >= start || nowMinutes < end // midnight crossing, e.g. 21:00–07:00
            }
            if (!inWindow) continue
            return b
        }
        return null
    }

    fun activeBlock(now: Calendar = Calendar.getInstance()): Block? {
        val b = matchBlockJSON(now) ?: return null
        // console "unlock" suspends the running window until it would
        // naturally end — while the grace lasts the window is a no-op
        if (Store.blockGraceUntilMs > now.timeInMillis) return null
        return Block(
            name = b.optString("name", "Zeitfenster"),
            includeAvailable = b.optBoolean("include_available", false),
            musicAllowed = b.optBoolean("music_allowed", true),
            endHHmm = b.optString("end", "00:00"),
        )
    }

    /** The window currently running, ignoring any unlock grace — paired
     *  with its natural end timestamp. Midnight-crossing windows end at
     *  the next occurrence of their end time (at 06:00 a 21:00–07:00
     *  window ends TODAY 07:00, at 22:00 it ends TOMORROW). */
    class RunningWindow(val name: String, val endHHmm: String, val endMs: Long)

    fun runningWindow(): RunningWindow? {
        val now = Calendar.getInstance()
        val b = matchBlockJSON(now) ?: return null
        val endMin = parseHHmm(b.optString("end", "00:00"))
        val end = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, endMin / 60)
            set(Calendar.MINUTE, endMin % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (end.timeInMillis <= now.timeInMillis) end.add(Calendar.DAY_OF_YEAR, 1)
        return RunningWindow(
            b.optString("name", "Zeitfenster"),
            b.optString("end", "00:00"),
            end.timeInMillis,
        )
    }

    private fun parseHHmm(s: String): Int {
        return try {
            val parts = s.split(":")
            parts[0].toInt() * 60 + parts[1].toInt()
        } catch (t: Throwable) {
            0
        }
    }

    // ---------------------------------------------------------------
    // the decision machine (order matters!)
    // ---------------------------------------------------------------

    /** System surfaces where uninstalling / disabling the protection lives.
     *  Nothing-OS showed that the admin-disable flow is reachable with a
     *  single tap — these areas are therefore only usable while a parent
     *  unlocked them (overlay PIN → 10 min grace, or a global pause). */
    private val protectedPkgs = setOf(
        "com.android.settings",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
    )

    fun isProtectedSurface(pkg: String): Boolean = pkg in protectedPkgs

    // cached package name of the ACTIVE input method — the keyboard is a
    // critical surface: a budget-out wall over the IME made PIN entry
    // impossible, locking the parent out of their own unlock path
    @Volatile private var imePkgCache: String? = null
    private fun currentImePkg(context: Context): String? {
        imePkgCache?.let { return it }
        val flat = try {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD,
            )
        } catch (_: Throwable) {
            null
        } ?: return null
        imePkgCache = ComponentName.unflattenFromString(flat)?.packageName
        return imePkgCache
    }

    fun decide(context: Context, pkg: String): Decision {
        // 0. parent pause / remote lock
        if (Store.remoteLocked) {
            if (isCritical(context, pkg) || pkg == context.packageName ||
                pkg == currentImePkg(context)
            ) {
                return Decision(true)
            }
            return Decision(false, "remote_lock", null)
        }
        if (paused()) return Decision(true)

        // 1. never block critical system surfaces — including the keyboard
        if (isCritical(context, pkg) || pkg == context.packageName ||
            pkg == currentImePkg(context)
        ) {
            return Decision(true)
        }

        // 1b. tamper-critical surfaces — needs the parent (PIN grace window).
        // They NEVER fall through to app_rules: an explicit ⛔ set in the
        // console once re-blocked the settings package INSIDE the grace
        // window and walled the system's widget-bind dialog mid-flow.
        if (isProtectedSurface(pkg)) {
            return if (System.currentTimeMillis() > Store.settingsGraceUntil) {
                Decision(false, "protected", null)
            } else {
                Decision(true)
            }
        }

        val p = Policy.cached() ?: return Decision(true) // no policy yet -> observe only
        val rules = p.raw.optJSONObject("app_rules") ?: JSONObject()
        val rule = ruleFor(pkg, rules)

        // 2. always blocked
        if (rule == "blocked") return Decision(false, "app_blocked", null)

        // 3. time blocks
        val block = activeBlock()
        if (block != null) {
            val restrictedClass = rule == "restricted" || rule == "screen" || rule == "both"
            val availableHit = rule == "available" && block.includeAvailable
            val musicHit = (rule == "music" || rule == "both") && !block.musicAllowed
            if (restrictedClass || availableHit || musicHit) {
                return Decision(false, "block", block.name)
            }
            // available/music apps with permissive blocks carry on
            if (rule == "available" || rule == "music") {
                if (rule == "music") return Decision(true)
                return Decision(true)
            }
        }

        // 4. timers
        if (rule == "restricted" || rule == "screen" || rule == "both") {
            if (screenRemainingMin() <= 0) return Decision(false, "screen_budget", null)
        }
        if (rule == "music" || rule == "both") {
            if (musicRemainingMin() <= 0) return Decision(false, "music_budget", null)
        }

        return Decision(true)
    }

    /**
     * Media decision — separate because playback can run in background.
     * Returns null when playback is fine (count it), or a decision to pause.
     */
    fun decideMedia(context: Context, pkg: String?): Decision? {
        if (pkg == null) return null
        if (Store.remoteLocked) return Decision(false, "remote_lock", null)
        if (paused()) return null
        val p = Policy.cached() ?: return null
        val rules = p.raw.optJSONObject("app_rules") ?: JSONObject()
        val rule = ruleFor(pkg, rules)
        if (rule != "music" && rule != "both") return null // not listening-managed

        val block = activeBlock()
        if (block != null && !block.musicAllowed) {
            return Decision(false, "block", block.name)
        }
        if (musicRemainingMin() <= 0) {
            return Decision(false, "music_budget", null)
        }
        return null // allowed — playing time ticks the music budget
    }

    /** Whether playback of this package counts against the music budget. */
    fun isMusicManaged(pkg: String?): Boolean {
        if (pkg == null) return false
        val p = Policy.cached() ?: return false
        val rules = p.raw.optJSONObject("app_rules") ?: JSONObject()
        val rule = ruleFor(pkg, rules)
        return rule == "music" || rule == "both"
    }

    // ---------------------------------------------------------------
    // warnings
    // ---------------------------------------------------------------
    fun warnIfNeeded(): String? {
        val p = Policy.cached() ?: return null
        if (p.warnAt.isEmpty()) return null
        val screen = screenRemainingMin()

        // warn when crossing a threshold from above, once per threshold
        for (w in p.warnAt) {
            val key = "screen_$w"
            if (screen in (w - 1) downTo 0 && !warned.contains(key)) {
                warned.add(key)
                persistCounters()
                return "Noch $screen Min Bildschirmzeit"
            }
        }
        return null
    }

    // ---------------------------------------------------------------
    // critical apps: never blocked (launcher, systemui, dialer, phone UI)
    // ---------------------------------------------------------------
    private val criticalCache: MutableSet<String> = mutableSetOf()

    // ---------------------------------------------------------------
    // parent PIN (hash contract with the console: sha256("funkstille:v1:"+pin))
    // ---------------------------------------------------------------
    const val PIN_PREFIX = "funkstille:v1:"

    fun parentPinMatches(pin: String): Boolean {
        val p = Policy.cached() ?: return false
        val stored = p.raw.optString("parent_pin_hash", "")
        if (stored.isEmpty()) return false
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest((PIN_PREFIX + pin).toByteArray())
        val hex = digest.joinToString("") { String.format("%02x", it) }
        return hex == stored
    }

    fun isCritical(context: Context, pkg: String): Boolean {
        if (pkg == "com.android.systemui") return true
        // system extension package (A14/15): hosts autofill + input-method
        // helper windows — its a11y events kept a budget-out wall glued over
        // the PIN dialog and keyboard on a real device
        if (pkg == "com.google.android.ext.services") return true

        if (criticalCache.isEmpty()) {
            val pm = context.packageManager
            fun put(intent: android.content.Intent) {
                try {
                    for (ri in pm.queryIntentActivities(intent, 0)) {
                        criticalCache.add(ri.activityInfo.packageName)
                    }
                } catch (_: Throwable) {
                }
            }
            put(android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME))
            put(android.content.Intent(android.content.Intent.ACTION_DIAL))
            try {
                val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? android.telecom.TelecomManager
                telecom?.defaultDialerPackage?.let { criticalCache.add(it) }
            } catch (_: Throwable) {
            }
        }
        // com.android.settings resolves the HOME intent (fallback launcher
        // activity on AOSP/Nothing OS) — it must NOT be treated as critical:
        // the uninstall/disable paths live there.
        return criticalCache.contains(pkg) && !isProtectedSurface(pkg)
    }
}
