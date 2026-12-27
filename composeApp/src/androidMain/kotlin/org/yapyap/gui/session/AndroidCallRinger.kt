package org.yapyap.gui.session

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper

/** How loud the call waiting tone is beside the call, out of 100. */
private const val WAITING_VOLUME = 60
private const val WAITING_MILLIS = 600

/**
 * Rings with the phone's own ringtone, at its ring volume and silent when the phone is, and with the system's call
 * waiting tone inside a call. Only for a call that rings in the open app: outside it the notification rings
 * ([AndroidCallSink]).
 */
class AndroidCallRinger(context: Context) : CallRinger {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    // On the main thread only.
    private var ringtone: Ringtone? = null

    override fun play(sound: RingSound?) {
        main.post {
            ringtone?.stop()
            ringtone = null
            runGuarded {
                when (sound) {
                    RingSound.RINGTONE -> ring()
                    RingSound.CALL_WAITING -> callWaiting()
                    null -> Unit
                }
            }
        }
    }

    private fun ring() {
        // None when the user chose silence as the ringtone.
        val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE) ?: return
        ringtone = RingtoneManager.getRingtone(context, uri)?.apply {
            audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            isLooping = true
            play()
        }
    }

    private fun callWaiting() {
        val tones = ToneGenerator(AudioManager.STREAM_VOICE_CALL, WAITING_VOLUME)
        tones.startTone(ToneGenerator.TONE_SUP_CALL_WAITING, WAITING_MILLIS)
        main.postDelayed(tones::release, WAITING_MILLIS.toLong())
    }
}
