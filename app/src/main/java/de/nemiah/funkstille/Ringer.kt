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

/**
 * Find-my-phone: play the alarm sound at full volume on the ALARM stream
 * (sounds even in silent/vibrate mode) plus a vibration pattern.
 * Runs ~30 s or until stopped again.
 */
object Ringer {

    private const val TAG = "Ringer"
    private const val DURATION_MS = 30_000L

    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private val handler = Handler(Looper.getMainLooper())
    private val stopRunnable = Runnable { stop() }

    fun ring(context: Context) {
        stop()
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

            player = MediaPlayer().apply {
                setDataSource(context, uri)
                setAudioStreamType(AudioManager.STREAM_ALARM)
                isLooping = true
                prepare()
                start()
            }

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

    fun stop() {
        handler.removeCallbacks(stopRunnable)
        try {
            player?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (_: Throwable) {
        }
        player = null
        try {
            vibrator?.cancel()
        } catch (_: Throwable) {
        }
        vibrator = null
    }
}
