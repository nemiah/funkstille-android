package de.nemiah.funkstille

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Find-my-phone: play the alarm sound at full volume on the ALARM stream
 * (sounds even in silent/vibrate mode) plus a vibration pattern.
 * Runs ~30 s or until stopped again.
 *
 * Hardened after the 2027-01-01 incident: processCommands has three racing
 * callers (SSE, the 45 s poll, the start catch-up) and every one fired its
 * own ring() for the SAME still-pending commands — unsynchronized ring/stop
 * interleaving leaked a dozen orphaned players that no stop button could
 * reach (only a process kill silenced them). Now every method holds the
 * singleton lock and stop() releases EVERY player this object ever created.
 */
object Ringer {

    private const val TAG = "Ringer"
    private const val DURATION_MS = 30_000L

    private var player: MediaPlayer? = null

    // every MediaPlayer this object created — leaked ones would keep
    // playing until process death, exactly the "can't turn it off" trap
    private val players = CopyOnWriteArrayList<MediaPlayer>()

    private var vibrator: Vibrator? = null
    private val handler = Handler(Looper.getMainLooper())
    private val stopRunnable = Runnable { stop() }

    @Synchronized
    fun ring(context: Context) {
        stopLocked()
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(
                AudioManager.STREAM_ALARM,
                am.getStreamMaxVolume(AudioManager.STREAM_ALARM),
                0,
            )

            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: return

            val p = MediaPlayer()
            // tracked BEFORE anything can throw — an orphan is impossible now
            players.add(p)
            p.setDataSource(context, uri)
            p.setAudioStreamType(AudioManager.STREAM_ALARM)
            p.isLooping = true
            p.prepare()
            p.start()
            player = p

            vibrator = (context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.apply {
                val pattern = longArrayOf(0, 600, 400, 600, 400)
                vibrate(VibrationEffect.createWaveform(pattern, 0))
            }

            handler.postDelayed(stopRunnable, DURATION_MS)
            Log.i(TAG, "ringing (alarm stream, max volume, ${DURATION_MS / 1000}s)")
        } catch (t: Throwable) {
            Log.w(TAG, "ring failed", t)
        }
    }

    @Synchronized
    fun stop() {
        stopLocked()
    }

    private fun stopLocked() {
        handler.removeCallbacks(stopRunnable)
        val released = players.size
        for (p in players) {
            try {
                if (p.isPlaying) p.stop()
            } catch (_: Throwable) {
                // already stopped/failed — the release below must still run
            }
            try {
                p.release()
            } catch (_: Throwable) {
            }
        }
        players.clear()
        player = null
        try {
            vibrator?.cancel()
        } catch (_: Throwable) {
        }
        vibrator = null
        Log.i(TAG, "stopped ($released tracked player(s) released)")
    }

    /** Whether a ring is currently playing — the console's Klingeln button
     *  is a toggle: a second command while ringing silences the device. */
    @Synchronized
    fun isRinging(): Boolean = try {
        player?.isPlaying == true
    } catch (_: Throwable) {
        false
    }
}
