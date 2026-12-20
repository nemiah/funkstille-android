package de.nemiah.funkstille

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.util.Log

/**
 * The locked-down tier. Applied when the app is Device Owner (provisioned
 * once via `adb shell dpm set-device-owner de.nemiah.funkstille/.KidDeviceAdminReceiver`
 * right after setup, before any account is added).
 *
 * Note: USB-debugging restrictions are deliberately NOT set during
 * development/testing so the test phone stays reachable over adb.
 */
object OwnerProvisioner {

    private const val TAG = "OwnerProvisioner"

    fun apply(context: Context) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(context.packageName)) return

        val cn = ComponentName(context, KidDeviceAdminReceiver::class.java)
        Log.i(TAG, "device owner detected — applying lockdown")

        try {
            dpm.setUninstallBlocked(cn, context.packageName, true)
            dpm.addUserRestriction(cn, UserManager.DISALLOW_SAFE_BOOT)
            dpm.addUserRestriction(cn, UserManager.DISALLOW_FACTORY_RESET)
            dpm.addUserRestriction(cn, UserManager.DISALLOW_ADD_USER)
            dpm.addUserRestriction(cn, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
            Log.i(TAG, "owner restrictions applied")
        } catch (t: Throwable) {
            Log.w(TAG, "owner restrictions failed", t)
        }

        // silent permission grants
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                for (perm in listOf(
                    android.Manifest.permission.POST_NOTIFICATIONS,
                )) {
                    dpm.setPermissionGrantState(
                        cn,
                        context.packageName,
                        perm,
                        DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "permission grants failed", t)
        }

        // media notification-listener grant: no public SDK call —
        // stays a one-tap manual step in the setup card (adb: cmd notification allow_listener)

        // auto-enable the accessibility foreground watcher (WRITE_SECURE_SETTINGS)
        try {
            val resolver = context.contentResolver
            val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            val current = Settings.Secure.getString(resolver, key) ?: ""
            val component = ComponentName(context, FgWatchService::class.java).flattenToString()
            if (!current.split(":").any { it.equals(component, ignoreCase = true) }) {
                val next = if (current.isBlank()) component else "$current:$component"
                Settings.Secure.putString(resolver, key, next)
            }
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            Log.i(TAG, "accessibility watcher enabled")
        } catch (t: Throwable) {
            Log.w(TAG, "accessibility enable failed", t)
        }

        // report tier to the console
        Thread {
            PbApi.updateProtectionTier("owner")
        }.start()
    }
}
