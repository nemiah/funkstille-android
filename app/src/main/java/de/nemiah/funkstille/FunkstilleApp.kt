package de.nemiah.funkstille

import android.app.Application

class FunkstilleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        installCrashMarker()
        Store.init(this)
        WatchdogWorker.schedule(this)

        // was the previous death a crash rather than an OEM kill? —
        // ship the marker to the parent feed, then clear it
        val crashed = Store.crashMarker
        if (crashed.isNotEmpty()) {
            Store.crashMarker = ""
            Thread {
                PbApi.postEvent("info", "Funkstille wurde durch einen Absturz beendet: $crashed")
            }.start()
        }

        // OneUI kill tally: this birth exists because the previous process
        // ended — count it and warn the parent console once the pattern
        // becomes systemic (a single restart can be a benign reboot)
        val deaths = Store.noteProcessBirth()
        if (deaths >= 2 && Store.killHintDoneDay != Store.todayLocal()) {
            Store.killHintDoneDay = Store.todayLocal()
            Thread {
                PbApi.postEvent(
                    "info",
                    "Hinweis: Das Gerät hat Funkstille heute $deaths× beendet. " +
                        "Empfehlung auf dem Gerät: Akku → Hintergrund-Auslastungsgrenzen → " +
                        "„Nie schlafende Apps“ → Funkstille hinzufügen.",
                )
            }.start()
        }
    }

    /** Distinguish future deaths: crash-marker before the process dies,
     *  so the next birth knows WHO ended it (us vs. the OEM). */
    private fun installCrashMarker() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                Store.crashMarker = "${e.javaClass.simpleName} in ${t.name}"
            } catch (_: Throwable) {
                // Store not initialized yet — nothing we can persist
            }
            prev?.uncaughtException(t, e)
        }
    }
}
