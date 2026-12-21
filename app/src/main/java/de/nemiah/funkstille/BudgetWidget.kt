package de.nemiah.funkstille

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * Home-screen widget: both budget blocks (screen + music) with the same
 * numbers and colors as the app card — always visible, one tap away from
 * the full status. Renders on every launcher (RemoteViews, no SystemUI
 * middleman — unlike the QS tile, OEMs cannot swallow the values).
 *
 * Updates are pushed by the watcher loop via [refreshIfChanged] whenever
 * a remaining-minute value flips (grants included); onUpdate only covers
 * (re)placements and the 30-min system backstop.
 */
class BudgetWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        render(context, manager, ids)
    }

    companion object {
        // last values pushed — a RemoteViews IPC per minute flip is plenty,
        // unchanged values never re-send
        @Volatile private var lastKey = ""

        private val BG_KEYS = mapOf(
            "green" to R.drawable.widget_bg,
            "night" to R.drawable.widget_bg_night,
            "blue" to R.drawable.widget_bg_blue,
            "coffee" to R.drawable.widget_bg_coffee,
            "violet" to R.drawable.widget_bg_violet,
            "transparent" to R.drawable.widget_bg_transparent,
        )

        private fun bgRes(context: Context, id: Int): Int {
            val key = context
                .getSharedPreferences("widgets", Context.MODE_PRIVATE)
                .getString("bg_$id", "green")
            return BG_KEYS[key] ?: R.drawable.widget_bg
        }

        fun setBackgroundKey(context: Context, id: Int, key: String) {
            context.getSharedPreferences("widgets", Context.MODE_PRIVATE)
                .edit().putString("bg_$id", key).apply()
        }

        /** One shot render (color change, placement config, manual). */
        fun renderNow(context: Context, ids: IntArray) {
            try {
                render(context, AppWidgetManager.getInstance(context), ids)
            } catch (_: Throwable) {
            }
        }

        /** Called from the watcher loop. No-op when no widget is placed. */
        fun refreshIfChanged(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, BudgetWidget::class.java))
                if (ids.isEmpty()) return
                Engine.loadCounters()
                if (Policy.cached() == null) return
                val key = valueKey()
                if (key == lastKey) return
                lastKey = key
                render(context, manager, ids)
            } catch (_: Throwable) {
            }
        }

        /** null = no policy yet; -2 encodes "music unlimited" (∞). */
        private fun screenLeftOrNull(): Int? =
            Policy.cached()?.let { Engine.screenRemainingMin().coerceAtLeast(0) }

        private fun musicLeftOrNull(): Int? =
            Policy.cached()?.let {
                val r = Engine.musicRemainingMin()
                if (r == Int.MAX_VALUE) -2 else r.coerceAtLeast(0)
            }

        private fun valueKey(): String =
            "${screenLeftOrNull() ?: -1}|${musicLeftOrNull() ?: -1}|" +
                "${Store.screenGrantedMin}|${Store.musicGrantedMin}"

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
            Engine.loadCounters()
            val scrLeft = screenLeftOrNull() ?: return // nothing meaningful to show yet
            val musLeft = musicLeftOrNull() ?: -1

            // same meter math as BudgetUi.fill (used/(used+left), 0..100)
            fun frac(usedMs: Long, left: Int): Int {
                val total = usedMs + left * 60_000L
                return if (total <= 0) 0 else ((usedMs * 100 / total).toInt()).coerceIn(0, 100)
            }

            fun grantShort(granted: Int): String =
                if (granted > 0) context.getString(R.string.grant_short_fmt, granted) else ""

            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

            // one RemoteViews per widget: the background choice is per id
            for (id in ids) {
                val rv = RemoteViews(context.packageName, R.layout.widget_budget).apply {
                    setTextViewText(
                        R.id.widScreenLeft,
                        context.getString(R.string.minutes_left_fmt, scrLeft) + grantShort(Store.screenGrantedMin),
                    )
                    setTextViewText(
                        R.id.widMusicLeft,
                        if (musLeft == -2) "∞" else context.getString(R.string.minutes_left_fmt, musLeft) + grantShort(Store.musicGrantedMin),
                    )
                    setProgressBar(R.id.widScreenBar, 100, frac(Store.screenUsedMs, scrLeft), false)
                    setProgressBar(R.id.widMusicBar, 100, if (musLeft <= -1) 0 else frac(Store.musicUsedMs, musLeft), false)
                    setOnClickPendingIntent(R.id.wid_root, open)
                    setInt(R.id.wid_root, "setBackgroundResource", bgRes(context, id))
                }
                manager.updateAppWidget(id, rv)
            }
        }
    }
}
