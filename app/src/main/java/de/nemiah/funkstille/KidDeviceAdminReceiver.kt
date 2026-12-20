package de.nemiah.funkstille

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent

/**
 * Standard protection tier: device admin gives uninstall protection and
 * remote screen lock. Two independent admin components exist — even if one
 * gets deactivated, the other still blocks uninstalling the app.
 *
 * Every deactivation attempt drops a full-screen parent-PIN wall
 * (GateLockActivity) over Android's confirm dialog, so without the PIN the
 * deactivation can never actually be confirmed.
 */
open class KidDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        // parent just passed a PIN wall → let the Settings flow proceed
        val grace = Store.adminGraceUntil - System.currentTimeMillis()
        if (grace > 0) {
            return context.getString(R.string.admin_disable_warning)
        }

        Thread {
            PbApi.postEvent("tamper", "Versuch, den Geräteschutz zu deaktivieren!")
        }.start()

        val wall = Intent(context, GateLockActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )
            putExtra("admin_class", this@KidDeviceAdminReceiver.javaClass.name)
        }
        context.startActivity(wall)
        return context.getString(R.string.admin_disable_warning)
    }

    override fun onEnabled(context: Context, intent: Intent) {
        PbApi.postEvent("info", "Geräteschutz (${javaClass.simpleName}) aktiviert")
    }
}

/**
 * Second, independent device-admin component with the same policies. Must be
 * deactivated separately (through its own PIN wall) before the app can be
 * uninstalled — halves the odds of casual tampering.
 */
class BackupAdminReceiver : KidDeviceAdminReceiver()
