package de.nemiah.funkstille

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick-settings tile: the kid's remaining SCREEN time, one swipe away in
 * the notification shade. Shows the same number as the app card and the
 * block wall (budget + grants − used); tapping opens MainActivity.
 *
 * Lifecycle reality: the tile only listens while the shade is visible —
 * onStartListening fires on every pull-down, so the values are fresh
 * where it matters. The watcher loop can push mid-open changes by calling
 * [requestRefresh] (a no-op unless the tile is added).
 */
class BudgetTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        Engine.loadCounters()
        qsTile?.let { tile ->
            val policy = Policy.cached()
            val remaining =
                if (policy == null) {
                    getString(R.string.tile_no_policy)
                } else {
                    val left = Engine.screenRemainingMin().coerceAtLeast(0)
                    getString(R.string.tile_state_fmt, left)
                }
            if (Build.VERSION.SDK_INT >= 33) {
                // two-line layout like system tiles (e.g. Night Light's
                // "An um 19:00"): name on top, remaining time underneath
                tile.label = getString(R.string.tile_label)
                tile.subtitle = remaining
            } else {
                // single line — the label carries the remaining time
                tile.label = remaining
            }
            tile.contentDescription = "${getString(R.string.tile_label)}: $remaining"
            tile.state = Tile.STATE_ACTIVE
            tile.updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE),
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        private fun cmp(context: Context) =
            ComponentName(context, BudgetTileService::class.java)

        /** Nudge the system to call onStartListening (no-op when not added). */
        fun requestRefresh(context: Context) {
            try {
                requestListeningState(context, cmp(context))
            } catch (_: Throwable) {
            }
        }
    }
}
