package de.nemiah.funkstille

import android.content.Context
import org.json.JSONObject

/** Subset of the server policy relevant for display + enforcement decisions. */
class Policy private constructor(
    val version: Long,
    val screenMinutes: Int,
    val screenReset: String,
    val musicMinutes: Int,
    val musicReset: String,
    val warnAt: List<Int>,
    val bonusCap: Int,
    val raw: JSONObject,
) {
    companion object {
        fun parse(json: JSONObject): Policy = Policy(
            version = json.optLong("version", 0),
            screenMinutes = json.optInt("screen_minutes", 120),
            screenReset = json.optString("screen_reset", "00:00"),
            musicMinutes = json.optInt("music_minutes", 120),
            musicReset = json.optString("music_reset", "00:00"),
            warnAt = json.optJSONArray("warn_at")?.let { ja ->
                (0 until ja.length()).mapNotNull { ja.optInt(it, -1).takeIf { n -> n > 0 } }
            } ?: emptyList(),
            bonusCap = json.optInt("bonus_cap", 0),
            raw = json,
        )

        fun cached(): Policy? =
            Store.policyJson.takeIf { it.isNotEmpty() }?.let {
                try {
                    parse(JSONObject(it))
                } catch (t: Throwable) {
                    null
                }
            }
    }

    fun summary(context: Context): String = context.getString(
        R.string.policy_summary,
        screenMinutes,
        screenReset,
        musicMinutes,
        musicReset,
        version,
    )
}
