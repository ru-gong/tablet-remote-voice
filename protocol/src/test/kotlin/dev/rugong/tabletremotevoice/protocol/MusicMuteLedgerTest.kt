// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MusicMuteLedgerTest {
    @Test
    fun unmuteOnlyWhenThisHoldMutedAnAudibleStream() {
        val ledger = MusicMuteLedger()
        assertEquals(MusicMuteRestore.NONE, ledger.end())

        assertTrue(ledger.begin(alreadyMuted = false))
        assertFalse(ledger.begin(alreadyMuted = false))
        assertTrue(ledger.active)
        assertEquals(MusicMuteRestore.UNMUTE, ledger.end())
        assertFalse(ledger.active)
        assertEquals(MusicMuteRestore.NONE, ledger.end())
    }

    @Test
    fun keepAMuteTheUserAlreadySet() {
        val ledger = MusicMuteLedger()
        assertTrue(ledger.begin(alreadyMuted = true))
        assertEquals(MusicMuteRestore.KEEP_MUTED, ledger.end())
        assertTrue(ledger.begin(alreadyMuted = false))
        assertEquals(MusicMuteRestore.UNMUTE, ledger.end())
    }
}
