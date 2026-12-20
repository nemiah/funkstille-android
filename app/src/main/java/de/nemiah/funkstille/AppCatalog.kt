package de.nemiah.funkstille

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import java.security.MessageDigest

/**
 * Syncs the launchable app inventory to the console so the parent edits
 * real app names instead of raw package strings.
 */
object AppCatalog {

    private const val TAG = "AppCatalog"

    data class AppEntry(val pkg: String, val label: String)

    fun launchableApps(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val out = ArrayList<AppEntry>()
        try {
            for (ri in pm.queryIntentActivities(intent, 0)) {
                val pkg = ri.activityInfo.packageName
                if (pkg == context.packageName) continue
                val label = try {
                    pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
                } catch (_: Throwable) {
                    pkg
                }
                val isSystem =
                    (pm.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                        label.isBlank()
                if (!isSystem) {
                    out.add(AppEntry(pkg, label))
                }
            }
        } catch (_: Throwable) {
        }
        out.sortBy { it.label.lowercase() }
        // dedupe (multiple launcher activities per app)
        val seen = HashSet<String>()
        return out.filter { seen.add(it.pkg) }
    }

    /** Cheap fingerprint to detect inventory changes without full re-upload. */
    fun fingerprint(apps: List<AppEntry>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (a in apps) {
            md.update(a.pkg.toByteArray())
            md.update(0)
        }
        return md.digest().joinToString("") { String.format("%02x", it) }
    }

    /** Render an app's launcher icon to a compact PNG (96×96). */
    fun renderIconPng(context: Context, pkg: String, sizePx: Int = 96): ByteArray? {
        return try {
            val pm = context.packageManager
            val drawable = pm.getApplicationIcon(pkg)
            val bmp = android.graphics.Bitmap.createBitmap(sizePx, sizePx, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            drawable.setBounds(0, 0, sizePx, sizePx)
            drawable.draw(canvas)
            val out = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray()
        } catch (t: Throwable) {
            null
        }
    }

    private fun uploadIcon(context: Context, recordId: String, pkg: String): Boolean {
        val png = renderIconPng(context, pkg) ?: return false
        return PbApi.uploadRecordFile(recordId, "installed_apps", "icon", "icon.png", "image/png", png)
    }

    /** Full reconciliation against the server. Called rarely (change, daily, or once for icons). */
    fun fullSync(context: Context): Boolean {
        val apps = launchableApps(context)
        Store.appSyncFingerprint = fingerprint(apps)

        var ok = true
        var iconsUploaded = 0

        // upsert all; upload the icon right after creating a row
        for (a in apps) {
            val newId = PbApi.upsertInstalledApp(a.pkg, a.label)
            if (newId != null && uploadIcon(context, newId, a.pkg)) {
                iconsUploaded++
            }
        }

        // prune removed packages + backfill icons for rows created before the icon feature
        val remote = PbApi.listInstalledAppRows() ?: return ok
        val localSet = apps.map { it.pkg }.toSet()
        for (i in 0 until remote.length()) {
            val row = remote.optJSONObject(i) ?: continue
            val pkg = row.optString("package")
            val rowId = row.optString("id")
            if (pkg.isEmpty() || rowId.isEmpty()) continue
            if (!localSet.contains(pkg)) {
                if (!PbApi.deleteRecord("installed_apps", rowId)) ok = false
            } else if (row.optString("icon").isEmpty() && uploadIcon(context, rowId, pkg)) {
                iconsUploaded++
            }
        }

        Store.lastAppSyncAt = System.currentTimeMillis()
        if (iconsUploaded > 0) Log.i(TAG, "icons uploaded: $iconsUploaded")

        return ok
    }

    /** Decides whether a full sync is due during syncOnce. */
    fun syncIfDue(context: Context, policyChanged: Boolean) {
        val apps = launchableApps(context)
        val fp = fingerprint(apps)
        val due = policyChanged ||
            fp != Store.appSyncFingerprint ||
            System.currentTimeMillis() - Store.lastAppSyncAt > 24 * 3600_000L ||
            !Store.iconBackfillDone
        if (due) {
            if (!Store.iconBackfillDone) Store.iconBackfillDone = true
            Store.appSyncFingerprint = fp
            fullSync(context)
        }
    }
}
