package org.yapyap.gui.session

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager

/** How loud the call waiting tone is beside the call, out of 100. */
private const val WAITING_VOLUME = 60
private const val WAITING_MILLIS = 600

/** Wait, buzz, pause; repeated for as long as the call rings. */
private val VIBRATION_MILLIS = longArrayOf(0, 1000, 1000)

/**
 * Rings with the phone's own ringtone, at its ring volume and silent when the phone is, vibrates unless the phone is
 * silent, and plays the system's call waiting tone inside a call. Only for a call that rings in the open app: outside
 * it the notification rings and vibrates ([AndroidCallSink]).
 */
class AndroidCallRinger(context: Context) : CallRinger {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    // Ends what plays now; on the main thread only.
    private var stop: (() -> Unit)? = null

    override fun play(sound: RingSound?) {
        main.post {
            stop?.invoke()
            stop = null
            runGuarded {
                stop = when (sound) {
                    RingSound.RINGTONE -> ringAndVibrate()
                    RingSound.CALL_WAITING -> callWaiting()
                    null -> null
                }
            }
        }
    }

    private fun ringAndVibrate(): () -> Unit {
        val stopVibrating = runGuarded { vibrate() }.getOrNull()
        val stopRinging = runGuarded { ring() }.getOrNull()
        return {
            stopVibrating?.invoke()
            stopRinging?.invoke()
        }
    }

    /** Null on a silent phone. From Android 13 on, the system applies the user's vibration settings for calls. */
    private fun vibrate(): (() -> Unit)? {
        if (context.getSystemService(AudioManager::class.java).ringerMode == AudioManager.RINGER_MODE_SILENT) return null
        val vibrator = context.getSystemService(VibratorManager::class.java).defaultVibrator
        val effect = VibrationEffect.createWaveform(VIBRATION_MILLIS, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_RINGTONE))
        } else {
            vibrator.vibrate(effect)
        }
        return vibrator::cancel
    }

    private fun ring(): (() -> Unit)? {
        // None when the user chose silence as the ringtone.
        val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE) ?: return null
        val ringtone = RingtoneManager.getRingtone(context, uri) ?: return null
        ringtone.audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        ringtone.isLooping = true
        ringtone.play()
        return ringtone::stop
    }

    /** The tone ends by itself; its generator is let go with the ringing. */
    private fun callWaiting(): () -> Unit {
        val tones = ToneGenerator(AudioManager.STREAM_VOICE_CALL, WAITING_VOLUME)
        tones.startTone(ToneGenerator.TONE_SUP_CALL_WAITING, WAITING_MILLIS)
        return tones::release
    }
}
