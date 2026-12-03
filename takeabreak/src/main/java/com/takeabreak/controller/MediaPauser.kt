package com.takeabreak.controller

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent

/**
 * Pauses active video/media playback when a daily time-limit overlay appears, without
 * requiring extra permissions or interfering with active phone/VoIP calls.
 *
 * Uses two complementary mechanisms:
 *  1. Requests permanent media audio focus ([AudioManager.AUDIOFOCUS_GAIN]), which causes
 *     video and audio players (YouTube, browsers, ExoPlayer/Media3 apps, social apps, etc.)
 *     to pause cleanly and not auto-resume unexpectedly when focus is later abandoned.
 *  2. Dispatches [KeyEvent.KEYCODE_MEDIA_PAUSE] (pause-only, never play/toggle) to active
 *     media sessions as a backup for players that honor media keys even when muted.
 */
class MediaPauser(context: Context) {
    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: AudioFocusRequest? = null

    fun pauseMedia() {
        val am = audioManager ?: return
        try {
            // Never disrupt an active voice/VoIP call or incoming ringtone.
            if (am.mode != AudioManager.MODE_NORMAL) return

            if (focusRequest == null) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(true)
                    .setOnAudioFocusChangeListener { }
                    .build()
                val result = am.requestAudioFocus(req)
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    focusRequest = req
                }
            }

            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        } catch (e: Exception) {
            Log.w(TAG, "Could not pause media playback", e)
        }
    }

    fun releaseFocus() {
        val am = audioManager ?: return
        val req = focusRequest ?: return
        focusRequest = null
        try {
            am.abandonAudioFocusRequest(req)
        } catch (e: Exception) {
            Log.w(TAG, "Could not abandon audio focus", e)
        }
    }

    companion object {
        private const val TAG = "TakeABreak"
    }
}
