package de.nemiah.funkstille

import android.content.Context

/**
 * Pushes engine counters to the console the moment a whole minute flips
 * (change-triggered), instead of waiting for the 5-minute heartbeat.
 * Called from the watcher and media loops after each tick — the actual
 * PATCH fires at most once per minute.
 */
object CounterReporter {

    fun maybeReport(context: Context) {
        val screenMin = (Engine.screenUsedMs / 60_000).toInt()
        val musicMin = (Engine.musicUsedMs / 60_000).toInt()

        if (screenMin != Store.lastReportedScreenMin || musicMin != Store.lastReportedMusicMin) {
            Thread {
                // mark as reported ONLY once the server actually took it.
                // The fire-and-forget pre-marker let offline minutes vanish:
                // the console showed day-old numbers for hours while the
                // device believed its reports had been delivered.
                if (PbApi.reportUsageCounters(screenMin, musicMin, Store.todayLocal())) {
                    Store.lastReportedScreenMin = screenMin
                    Store.lastReportedMusicMin = musicMin
                }
            }.start()
        }
    }

    /** After a Midnight reset, the next tick must report fresh zeros promptly. */
    fun invalidateTracking() {
        Store.lastReportedScreenMin = -1
        Store.lastReportedMusicMin = -1
    }
}
