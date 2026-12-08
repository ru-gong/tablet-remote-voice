// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.capture

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import dev.rugong.tabletremotevoice.Hub
import dev.rugong.tabletremotevoice.protocol.MusicMuteLedger
import dev.rugong.tabletremotevoice.protocol.MusicMuteRestore

/**
 * While a hold is being forwarded, pause UU's speaker playback.
 * UU plays the Mac's loopback return on STREAM_MUSIC and often ignores audio focus,
 * so the music stream is muted as well. Nothing is played locally.
 */
class ReturnAudioSilence(private val audio: AudioManager?) {
    private val ledger = MusicMuteLedger()
    private val handler = Handler(Looper.getMainLooper())
    private var focus: AudioFocusRequest? = null
    private var pending: MusicMuteRestore = MusicMuteRestore.NONE

    fun begin() {
        handler.removeCallbacksAndMessages(null)
        pending = MusicMuteRestore.NONE
        val manager = audio ?: return
        val alreadyMuted = try {
            @Suppress("DEPRECATION")
            manager.isStreamMute(AudioManager.STREAM_MUSIC)
        } catch (_: RuntimeException) {
            false
        }
        if (!ledger.begin(alreadyMuted)) return
        try {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setOnAudioFocusChangeListener { }
                .build()
            manager.requestAudioFocus(request)
            focus = request
            manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            Hub.log("按住期间已暂时静音平板媒体声音，避免网易 UU 把 Mac 上的录音绕回来。")
        } catch (thrown: RuntimeException) {
            restore(ledger.end())
            Hub.log("暂时静音平板媒体声音失败。")
        }
    }

    fun end(immediate: Boolean = false) {
        handler.removeCallbacksAndMessages(null)
        val action = ledger.end()
        if (action != MusicMuteRestore.NONE) pending = action
        val due = pending
        if (due == MusicMuteRestore.NONE) return
        if (immediate) {
            pending = MusicMuteRestore.NONE
            restore(due)
        } else {
            handler.postDelayed({
                if (ledger.active || pending == MusicMuteRestore.NONE) return@postDelayed
                val restoreNow = pending
                pending = MusicMuteRestore.NONE
                restore(restoreNow)
            }, 2_200)
        }
    }

    private fun restore(action: MusicMuteRestore) {
        if (action == MusicMuteRestore.NONE) return
        val manager = audio
        try {
            if (action == MusicMuteRestore.UNMUTE && manager != null) {
                manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                Hub.log("已恢复平板媒体声音。")
            }
        } finally {
            val request = focus
            focus = null
            if (request != null && manager != null) {
                try {
                    manager.abandonAudioFocusRequest(request)
                } catch (_: RuntimeException) {
                }
            }
        }
    }
}
