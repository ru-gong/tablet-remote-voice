// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.protocol

enum class MusicMuteRestore {
    /** No hold was silencing the stream. */
    NONE,

    /** This hold muted the stream. Put it back. */
    UNMUTE,

    /** The user had already muted it. Leave it muted. */
    KEEP_MUTED,
}

/**
 * Remembers whether a voice hold muted STREAM_MUSIC, so the matching end
 * restores the previous state exactly once.
 */
class MusicMuteLedger {
    var active: Boolean = false
        private set

    private var wasMuted: Boolean = false

    /** False when a hold is already silencing; the caller must not mute again. */
    fun begin(alreadyMuted: Boolean): Boolean {
        if (active) return false
        active = true
        wasMuted = alreadyMuted
        return true
    }

    fun end(): MusicMuteRestore {
        if (!active) return MusicMuteRestore.NONE
        active = false
        return if (wasMuted) MusicMuteRestore.KEEP_MUTED else MusicMuteRestore.UNMUTE
    }
}
