package de.nemiah.funkstille

/**
 * Shared parent-PIN gate logic: one escalating fail counter and lockout for
 * every entry point (app gate dialog, GateLockActivity over the admin
 * disable dialog). A wrong PIN anywhere locks everywhere.
 */
object Gate {

    fun remainingLockMs(): Long =
        (Store.gateLockedUntil - System.currentTimeMillis()).coerceAtLeast(0)

    /** Registers a failed PIN attempt, escalates the lockout, posts a tamper
     *  event. Returns the new lockout duration in ms. */
    fun registerFail(): Long {
        Store.gateFails += 1
        // 5s → 10s → 20s → 40s → 80s → … capped at 15 min
        val lockMs = (5000L shl (Store.gateFails - 1).coerceAtMost(5))
            .coerceAtMost(15 * 60_000L)
        Store.gateLockedUntil = System.currentTimeMillis() + lockMs
        val fails = Store.gateFails
        Thread {
            PbApi.postEvent("tamper", "Falsche Eltern-PIN ($fails. Versuch)")
        }.start()
        return lockMs
    }

    fun reset() {
        Store.gateFails = 0
    }
}
