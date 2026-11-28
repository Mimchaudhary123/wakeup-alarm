package com.wakeup.alarm

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper

/**
 * A short chime (about 3 seconds) for the reminders. It plays on the ALARM volume, so it is heard
 * in silent mode too. Used instead of vibration, because this phone's vibration motor is broken.
 */
object Chime {
    private val handler = Handler(Looper.getMainLooper())

    fun play(c: Context) {
        try {
            val app = c.applicationContext
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            // A clearly audible level, even if the alarm volume was left low.
            try {
                if (am.isStreamMute(AudioManager.STREAM_ALARM)) {
                    am.adjustStreamVolume(AudioManager.STREAM_ALARM, AudioManager.ADJUST_UNMUTE, 0)
                }
                val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                val want = Math.round(max * 0.7f)
                if (am.getStreamVolume(AudioManager.STREAM_ALARM) < want) {
                    am.setStreamVolume(AudioManager.STREAM_ALARM, want, 0)
                }
            } catch (e: Exception) {
            }
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            val speaker = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            val p = MediaPlayer()
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            p.setDataSource(app, uri)
            if (speaker != null) p.setPreferredDevice(speaker)
            p.isLooping = true
            p.setVolume(0.9f, 0.9f)
            p.prepare()
            p.start()
            handler.postDelayed({
                try {
                    p.stop()
                } catch (e: Exception) {
                }
                try {
                    p.release()
                } catch (e: Exception) {
                }
            }, 3000)
        } catch (e: Exception) {
            AppLog.add(c, "chime failed: " + e.javaClass.simpleName)
        }
    }
}
