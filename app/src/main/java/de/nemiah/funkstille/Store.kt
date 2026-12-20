package de.nemiah.funkstille

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Simple persistent state. The auth token never leaves the device except in API headers. */
object Store {
    /**
     * PocketBase base URL. Set per build in local.properties:
     * `funkstilleUrl=https://your-funkstille-host:8443`
     * (default: https://funkstille.app — see app/build.gradle)
     */
    val BASE_URL: String = BuildConfig.FUNKSTILLE_URL

    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences("funkstille", Context.MODE_PRIVATE)
    }

    private const val KEY_TOKEN = "token"
    private const val KEY_DEVICE_ID = "deviceId"
    private const val KEY_DEVICE_NAME = "deviceName"
    private const val KEY_POLICY = "policyJson"
    private const val KEY_LAST_OK = "lastOkAt"
    private const val KEY_SCREEN_GRANTED = "screenGrantedMin"
    private const val KEY_MUSIC_GRANTED = "musicGrantedMin"
    private const val KEY_PAUSE_UNTIL = "pauseUntilMs"
    private const val KEY_REMOTE_LOCK = "remoteLocked"
    private const val KEY_COUNTER_DAY = "counterDay"
    private const val KEY_SCREEN_USED = "screenUsedMs"
    private const val KEY_MUSIC_USED = "musicUsedMs"
    private const val KEY_WARNED = "warnedSet"
    private const val KEY_APP_SYNC_FP = "appSyncFingerprint"
    private const val KEY_APP_SYNC_AT = "lastAppSyncAt"

    val isPaired: Boolean get() = !token.isNullOrEmpty()

    var token: String?
        get() = prefs.getString(KEY_TOKEN, null)
        set(v) = prefs.edit().putString(KEY_TOKEN, v).apply()

    var deviceId: String?
        get() = prefs.getString(KEY_DEVICE_ID, null)
        set(v) = prefs.edit().putString(KEY_DEVICE_ID, v).apply()

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, "") ?: ""
        set(v) = prefs.edit().putString(KEY_DEVICE_NAME, v).apply()

    var policyJson: String
        get() = prefs.getString(KEY_POLICY, "") ?: ""
        set(v) = prefs.edit().putString(KEY_POLICY, v).apply()

    var lastOkAt: Long
        get() = prefs.getLong(KEY_LAST_OK, 0)
        set(v) = prefs.edit().putLong(KEY_LAST_OK, v).apply()

    var screenGrantedMin: Int
        get() = prefs.getInt(KEY_SCREEN_GRANTED, 0)
        set(v) = prefs.edit().putInt(KEY_SCREEN_GRANTED, v).apply()

    var musicGrantedMin: Int
        get() = prefs.getInt(KEY_MUSIC_GRANTED, 0)
        set(v) = prefs.edit().putInt(KEY_MUSIC_GRANTED, v).apply()

    var pauseUntilMs: Long
        get() = prefs.getLong(KEY_PAUSE_UNTIL, 0)
        set(v) = prefs.edit().putLong(KEY_PAUSE_UNTIL, v).apply()

    var remoteLocked: Boolean
        get() = prefs.getBoolean(KEY_REMOTE_LOCK, false)
        set(v) = prefs.edit().putBoolean(KEY_REMOTE_LOCK, v).apply()

    var counterDay: String
        get() = prefs.getString(KEY_COUNTER_DAY, "") ?: ""
        set(v) = prefs.edit().putString(KEY_COUNTER_DAY, v).apply()

    var screenUsedMs: Long
        get() = prefs.getLong(KEY_SCREEN_USED, 0)
        set(v) = prefs.edit().putLong(KEY_SCREEN_USED, v).apply()

    var musicUsedMs: Long
        get() = prefs.getLong(KEY_MUSIC_USED, 0)
        set(v) = prefs.edit().putLong(KEY_MUSIC_USED, v).apply()

    var warnedSet: Set<String>
        get() = prefs.getStringSet(KEY_WARNED, emptySet()) ?: emptySet()
        set(v) = prefs.edit().putStringSet(KEY_WARNED, v).apply()

    var appSyncFingerprint: String
        get() = prefs.getString(KEY_APP_SYNC_FP, "") ?: ""
        set(v) = prefs.edit().putString(KEY_APP_SYNC_FP, v).apply()

    var lastAppSyncAt: Long
        get() = prefs.getLong(KEY_APP_SYNC_AT, 0)
        set(v) = prefs.edit().putLong(KEY_APP_SYNC_AT, v).apply()

    var iconBackfillDone: Boolean
        get() = prefs.getBoolean("iconBackfillDone_v2", false)
        set(v) = prefs.edit().putBoolean("iconBackfillDone_v2", v).apply()

    var gateFails: Int
        get() = prefs.getInt("gateFails", 0)
        set(v) = prefs.edit().putInt("gateFails", v).apply()

    var gateLockedUntil: Long
        get() = prefs.getLong("gateLockedUntil", 0)
        set(v) = prefs.edit().putLong("gateLockedUntil", v).apply()

    /** 60 s window after a correct PIN in GateLockActivity — the parent may
     *  then finish the system-side admin deactivation without the wall. */
    var adminGraceUntil: Long
        get() = prefs.getLong("adminGraceUntil", 0)
        set(v) = prefs.edit().putLong("adminGraceUntil", v).apply()

    /** 10-min window after a correct Eltern-PIN on the protected-surface
     *  overlay: Settings/uninstall flows usable (parent at the device). */
    var settingsGraceUntil: Long
        get() = prefs.getLong("settingsGraceUntil", 0)
        set(v) = prefs.edit().putLong("settingsGraceUntil", v).apply()

    var usagePruneDone: Boolean
        get() = prefs.getBoolean("usagePruneDone", false)
        set(v) = prefs.edit().putBoolean("usagePruneDone", v).apply()

    var lastReportedScreenMin: Int
        get() = prefs.getInt("lastReportedScreenMin", -1)
        set(v) = prefs.edit().putInt("lastReportedScreenMin", v).apply()

    var lastReportedMusicMin: Int
        get() = prefs.getInt("lastReportedMusicMin", -1)
        set(v) = prefs.edit().putInt("lastReportedMusicMin", v).apply()

    // ------------------------------------------------------------------
    // date helpers matching PocketBase's "YYYY-MM-DD HH:mm:ss.SSSZ" format
    // ------------------------------------------------------------------
    private val pbFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    fun nowIso(): String = synchronized(pbFmt) { pbFmt.format(Date()) }

    fun isoAt(ms: Long): String = synchronized(pbFmt) { pbFmt.format(Date(ms)) }

    fun todayLocal(): String = synchronized(dayFmt) { dayFmt.format(Date()) }

    fun dayOf(ts: Long): String = synchronized(dayFmt) { dayFmt.format(Date(ts)) }
}
