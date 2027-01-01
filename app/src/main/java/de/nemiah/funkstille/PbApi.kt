package de.nemiah.funkstille

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Thin PocketBase REST client. All calls are synchronous — call from IO coroutines. */
object PbApi {
    private const val TAG = "PbApi"
    private val JSON = "application/json".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun url(path: String) = Store.BASE_URL + path

    private fun urlEncoded(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun Request.Builder.authorize(): Request.Builder {
        Store.token?.let { header("Authorization", it) }
        return this
    }

    // ------------------------------------------------------------------

    class PairResult(val token: String, val deviceId: String, val deviceName: String)

    // -----------------------------------------------------------------
    // API compatibility handshake — mirrors pb_hooks /api/funkstille/info.
    // REQUIRED_API: lowest server api this app build works with.
    // APP_API: the client level this build implements (server's min_client
    // above that → this build is known-broken, needs an update).
    // -----------------------------------------------------------------
    const val REQUIRED_API = 2
    const val APP_API = 2

    fun fetchServerInfo(): JSONObject? {
        return try {
            val req = Request.Builder().url(url("/api/funkstille/info")).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                JSONObject(resp.body?.string() ?: return null)
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** null = compatible, otherwise the issue key for the status displays. */
    fun apiIssue(): String? {
        val info = fetchServerInfo() ?: return null // info absent = legacy server, don't nag yet
        val api = info.optInt("api", -1)
        val minClient = info.optInt("min_client", -1)
        if (api in 0 until REQUIRED_API) return "server-old"
        if (minClient > APP_API) return "app-old"
        return null
    }

    fun pair(code: String, deviceName: String, model: String, appVersion: String): PairResult? {
        return try {
            val body = JSONObject()
                .put("code", code)
                .put("deviceName", deviceName)
                .put("model", model)
                .put("appVersion", appVersion)
            val req = Request.Builder()
                .url(url("/api/funkstille/pair"))
                .post(body.toString().toRequestBody(JSON))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string() ?: return null)
                PairResult(
                    token = obj.getString("token"),
                    deviceId = obj.getString("deviceId"),
                    deviceName = obj.optString("deviceName", deviceName),
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "pair failed", t)
            null
        }
    }

    private fun get(path: String): JSONObject? {
        return try {
            val req = Request.Builder().url(url(path)).authorize().get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    // 401/403/400 from PocketBase were swallowed silently here —
                    // log the code, a null-policy fetch is otherwise undebuggable
                    Log.w(TAG, "GET $path -> HTTP ${resp.code}")
                    if (resp.code == 401 || resp.code == 403) Store.noteAuthFail()
                    return null
                }
                Store.noteAuthOk()
                JSONObject(resp.body?.string() ?: return null)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "GET $path failed", t)
            null
        }
    }

    private fun post(path: String, body: JSONObject): Boolean {
        return try {
            val req = Request.Builder()
                .url(url(path))
                .authorize()
                .post(body.toString().toRequestBody(JSON))
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    Store.noteAuthOk()
                    true
                } else {
                    if (resp.code == 401 || resp.code == 403) Store.noteAuthFail()
                    Log.w(TAG, "POST $path -> HTTP ${resp.code}")
                    false
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "POST $path failed", t)
            false
        }
    }

    private fun patch(path: String, body: JSONObject): Boolean {
        return try {
            val req = Request.Builder()
                .url(url(path))
                .authorize()
                .patch(body.toString().toRequestBody(JSON))
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    Store.noteAuthOk()
                    true
                } else {
                    if (resp.code == 401 || resp.code == 403) Store.noteAuthFail()
                    Log.w(TAG, "PATCH $path -> HTTP ${resp.code}")
                    false
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "PATCH $path failed", t)
            false
        }
    }

    // ------------------------------------------------------------------

    fun fetchPolicy(): JSONObject? {
        val id = Store.deviceId ?: return null
        val obj = get("/api/collections/policies/records?perPage=1&filter=${urlEncoded("device='$id'")}") ?: return null
        val items = obj.optJSONArray("items") ?: return null
        return if (items.length() > 0) items.getJSONObject(0) else null
    }

    fun heartbeat(): Boolean {
        val id = Store.deviceId ?: return false
        return patch(
            "/api/collections/devices/records/$id",
            JSONObject().put("last_seen", Store.nowIso()),
        )
    }

    fun pendingCommands(): JSONArray? {
        val id = Store.deviceId ?: return null
        val obj = get(
            "/api/collections/commands/records?sort=created&perPage=20&filter=" +
                // status='' tolerated: creators are (should be) always set 'pending',
                // but any writer might forget — treat empty as pending.
                urlEncoded("device='$id' && (status='pending' || status='')"),
        ) ?: return null
        return obj.optJSONArray("items")
    }

    fun commandDone(id: String): Boolean =
        patch("/api/collections/commands/records/$id", JSONObject().put("status", "done"))

    /** Upsert absolute daily minutes for one package. Server row is unique per (device, day, package). */
    fun upsertUsage(day: String, pkg: String, minutes: Int): Boolean {
        val id = Store.deviceId ?: return false
        return try {
            val found = get(
                "/api/collections/app_usage/records?perPage=1&filter=" +
                    urlEncoded("device='$id' && day='$day' && package='$pkg'"),
            )
            val items = found?.optJSONArray("items")
            if (items != null && items.length() > 0) {
                val recordId = items.getJSONObject(0).getString("id")
                patch(
                    "/api/collections/app_usage/records/$recordId",
                    JSONObject().put("minutes", minutes),
                )
            } else {
                post(
                    "/api/collections/app_usage/records",
                    JSONObject()
                        .put("device", id)
                        .put("day", day)
                        .put("package", pkg)
                        .put("minutes", minutes),
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "upsertUsage failed for $pkg", t)
            false
        }
    }

    fun fetchGrants(): Pair<Int, Int>? {
        val id = Store.deviceId ?: return null
        val today = Store.todayLocal()
        return try {
            val obj = get(
                "/api/collections/time_grants/records?perPage=200&sort=-created&filter=" +
                    urlEncoded("device='$id' && day='$today'"),
            ) ?: return null
            val items = obj.optJSONArray("items") ?: return null
            var screen = 0
            var music = 0
            for (i in 0 until items.length()) {
                val it = items.optJSONObject(i) ?: continue
                when (it.optString("target")) {
                    "screen" -> screen += it.optInt("minutes", 0)
                    "music" -> music += it.optInt("minutes", 0)
                }
            }
            screen to music
        } catch (t: Throwable) {
            Log.w(TAG, "fetchGrants failed", t)
            null
        }
    }

    fun subscribeCommands(clientId: String): Boolean {
        val id = Store.deviceId ?: return false
        // broad filters: we receive all of our own events; handlers decide semantics
        val filter = "device='$id'"
        fun topic(collection: String): String {
            val options = JSONObject().put("query", JSONObject().put("filter", filter)).toString()
            return "$collection/*?options=" + URLEncoder.encode(options, "UTF-8")
        }
        return post(
            "/api/realtime",
            JSONObject()
                .put("clientId", clientId)
                .put(
                    "subscriptions",
                    JSONArray()
                        .put(topic("commands"))
                        .put(topic("time_grants"))
                        .put(topic("policies")),
                ),
        )
    }

    fun deleteRecord(collection: String, recordId: String): Boolean {
        return try {
            val req = Request.Builder()
                .url(url("/api/collections/$collection/records/$recordId"))
                .authorize()
                .delete()
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            Log.w(TAG, "DELETE $collection/$recordId failed", t)
            false
        }
    }

    /** Returns the record id when the row was newly created, null if it already existed. */
    fun upsertInstalledApp(pkg: String, label: String): String? {
        val id = Store.deviceId ?: return null
        return try {
            val found = get(
                "/api/collections/installed_apps/records?perPage=1&filter=" +
                    urlEncoded("device='$id' && package='$pkg'"),
            )
            val items = found?.optJSONArray("items")
            if (items != null && items.length() > 0) {
                null // row exists
            } else {
                val obj = JSONObject()
                    .put("device", id)
                    .put("package", pkg)
                    .put("label", label)
                val req = Request.Builder()
                    .url(url("/api/collections/installed_apps/records"))
                    .authorize()
                    .post(obj.toString().toRequestBody(JSON))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else JSONObject(resp.body?.string() ?: return null).optString("id")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "upsertInstalledApp failed for $pkg", t)
            null
        }
    }

    /** Multipart file upload onto an existing record field (e.g. icon). */
    fun uploadRecordFile(recordId: String, collection: String, field: String, filename: String, mime: String, bytes: ByteArray): Boolean {
        return try {
            val body = okhttp3.MultipartBody.Builder()
                .setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart(field, filename, bytes.toRequestBody(mime.toMediaType()))
                .build()
            val req = Request.Builder()
                .url(url("/api/collections/$collection/records/$recordId"))
                .authorize()
                .patch(body)
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            Log.w(TAG, "uploadRecordFile failed", t)
            false
        }
    }

    fun listInstalledAppRows(): JSONArray? {
        val id = Store.deviceId ?: return null
        val obj = get(
            "/api/collections/installed_apps/records?perPage=500&fields=id,package,icon&filter=" +
                urlEncoded("device='$id'"),
        ) ?: return null
        return obj.optJSONArray("items")
    }

    /** Device-level flag: report our tier (standard/owner) to the console. */
    fun updateProtectionTier(tier: String): Boolean {
        val id = Store.deviceId ?: return false
        return patch(
            "/api/collections/devices/records/$id",
            JSONObject().put("protection_tier", tier),
        )
    }

    /** Report the pause state so the console can toggle its button live. */
    fun reportPauseState(untilMs: Long?): Boolean {
        val id = Store.deviceId ?: return false
        val body = JSONObject()
        if (untilMs != null && untilMs > System.currentTimeMillis()) {
            body.put("paused_until", Store.isoAt(untilMs))
        } else {
            body.put("paused_until", JSONObject.NULL)
        }
        return patch("/api/collections/devices/records/$id", body)
    }

    /** Live engine counters for the console (per-day usage of both budgets). */
    fun reportUsageCounters(screenMin: Int, musicMin: Int, day: String): Boolean {
        val id = Store.deviceId ?: return false
        return patch(
            "/api/collections/devices/records/$id",
            JSONObject()
                .put("used_day", day)
                .put("used_screen_min", screenMin)
                .put("used_music_min", musicMin),
        )
    }

    /** What the kid is using right now (throttled: only on app switches). */
    fun reportCurrentApp(pkg: String?): Boolean {
        val id = Store.deviceId ?: return false
        return patch(
            "/api/collections/devices/records/$id",
            JSONObject().put("current_app", pkg ?: JSONObject.NULL),
        )
    }

    fun listUsageRows(): JSONArray? {
        val id = Store.deviceId ?: return null
        val obj = get(
            "/api/collections/app_usage/records?perPage=500&fields=id,package&filter=" +
                urlEncoded("device='$id'"),
        ) ?: return null
        return obj.optJSONArray("items")
    }

    fun postLocation(fix: Locator.Fix): Boolean {
        val id = Store.deviceId ?: return false
        return post(
            "/api/collections/location_updates/records",
            JSONObject()
                .put("device", id)
                .put("lat", fix.lat)
                .put("lng", fix.lng)
                .put("accuracy", fix.accuracy.toDouble()),
        )
    }

    fun postEvent(type: String, message: String): Boolean {
        val id = Store.deviceId ?: return false
        return post(
            "/api/collections/events/records",
            JSONObject()
                .put("device", id)
                .put("type", type)
                .put("message", message),
        )
    }
}
