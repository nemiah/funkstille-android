package de.nemiah.funkstille

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.util.Log

/**
 * On-demand location: one fresh fix per parent ping, then stop.
 * No continuous tracking — privacy- and battery-friendly.
 * Uses the platform LocationManager (no Google Play Services).
 */
object Locator {

    private const val TAG = "Locator"
    private const val TIMEOUT_MS = 20_000L
    private const val STALE_MS = 120_000L // an existing fix younger than this is good enough
    private const val RELAXED_MS = 45 * 60_000L // old fix better than no fix

    data class Fix(val lat: Double, val lng: Double, val accuracy: Float)

    /** Blocking call — run from IO context. Returns null when no fix was possible. */
    @SuppressLint("MissingPermission")
    fun fetchOne(context: Context): Fix? {
        if (!hasPermission(context)) {
            Log.w(TAG, "no location permission granted")
            return null
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = lm.getProviders(true)
        Log.i(TAG, "fetchOne: enabled providers=$providers (all=${lm.allProviders})")

        // 1) fresh enough last-known fix?
        val lastFresh = bestLastKnown(lm)
        Log.i(TAG, "fetchOne: fresh cached fix: ${lastFresh ?: "none"}")

        if (lastFresh != null) {
            Log.i(TAG, "using last-known fix (±${lastFresh.accuracy}m)")
            return toFix(lastFresh)
        }
        if (providers.isEmpty()) {
            Log.w(TAG, "no enabled location providers — is location off?")
            return null
        }

        // 2) request fresh updates from all providers; first good result wins
        return try {
            val lock = Object()
            var result: Location? = null
            var bestAcc = Float.MAX_VALUE
            val started = System.currentTimeMillis()
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (location.accuracy < bestAcc) {
                        bestAcc = location.accuracy
                        result = location
                    }
                    // good enough, or first fix after 8 s — don't make the parent wait
                    if (location.accuracy <= 100f || System.currentTimeMillis() - started > 8_000) {
                        synchronized(lock) { lock.notify() }
                    }
                }
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            }
            val providers = lm.getProviders(true)
            if (providers.isEmpty()) return null
            // Android 12+ requires a Looper on the main... we're on IO; create one
            val handler = android.os.Handler(Looper.getMainLooper())
            for (p in providers) {
                try {
                    lm.requestLocationUpdates(p, 0L, 0f, listener, handler.looper)
                    Log.i(TAG, "requesting updates from provider: $p")
                } catch (t: Throwable) {
                    Log.w(TAG, "requestLocationUpdates failed for $p: ${t.message}")
                }
            }
            synchronized(lock) {
                lock.wait(TIMEOUT_MS)
            }
            for (p in providers) {
                try {
                    lm.removeUpdates(listener)
                } catch (_: Throwable) {
                }
            }
            val best = result
            if (best != null) {
                Log.i(TAG, "fresh fix (±${best.accuracy}m)")
                toFix(best)
            } else {
                // fallback chain: relaxed cache → any cache ever
                val relaxed = bestLastKnown(lm, staleAfterMs = RELAXED_MS)
                if (relaxed != null) {
                    Log.i(TAG, "using cached fix (±${relaxed.accuracy}m, age ${((System.currentTimeMillis() - relaxed.time) / 60000)}m)")
                    toFix(relaxed)
                } else {
                    val any = bestLastKnown(lm, staleAfterMs = Long.MAX_VALUE)
                    if (any != null) toFix(any) else null
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "location fetch failed", t)
            null
        }
    }

    fun hasPermission(context: Context): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.ACCESS_FINE_LOCATION,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun bestLastKnown(lm: LocationManager, staleAfterMs: Long = STALE_MS): Location? {
        var best: Location? = null
        for (p in lm.getProviders(true)) {
            try {
                val l = lm.getLastKnownLocation(p) ?: continue
                if (System.currentTimeMillis() - l.time > staleAfterMs) continue
                if (best == null || l.accuracy < best.accuracy) best = l
            } catch (_: Throwable) {
            }
        }
        return best
    }

    private fun toFix(l: Location) = Fix(l.latitude, l.longitude, l.accuracy)
}
