// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.protocol

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SessionAndHidTest {
    @Test
    fun chordIsControlOptionShiftF19AndNeverFn() {
        val keys = TypelessChord.press() + TypelessChord.release()
        assertEquals(listOf(MacKey.CONTROL, MacKey.OPTION, MacKey.SHIFT, MacKey.F19), TypelessChord.press().map { it.code })
        assertTrue(keys.all { !it.function })
        assertTrue(keys.none { it.code.name == "FN" })
        assertEquals(0x50, MacKey.F19.virtualKey)
        assertEquals(0x3B, MacKey.CONTROL.virtualKey)
        assertFalse(SystemAudioPolicy.mayChangeDefaultInput)
        assertFalse(SystemAudioPolicy.mayChangeDefaultOutput)
        assertTrue("dIn " in SystemAudioPolicy.forbiddenSelectors)
    }

    @Test
    fun resampleSixteenToFortyEightAndConstantFortyOneK() {
        val up = StreamingResampler(16_000, 48_000)
        val spoken = up.process(shortArrayOf(0, 300)) + up.flush()
        assertArrayEquals(shortArrayOf(0, 100, 200, 300, 300, 300), spoken)
        val constant = ShortArray(160) { 1000 }
        val wide = StreamingResampler(16_000, 44_100)
        val rendered = wide.process(constant) + wide.flush()
        assertEquals(441, rendered.size)
        assertTrue(rendered.all { it == 1000.toShort() })
        val split = StreamingResampler(16_000, 48_000)
        val together = split.process(shortArrayOf(0)) + split.process(shortArrayOf(300)) + split.flush()
        assertArrayEquals(spoken, together)
        assertTrue(PlaybackRate.supported(48_000))
        assertFalse(PlaybackRate.supported(22_050))
    }

    @Test
    fun cueWaitHoldsAudioThenTailThenStop() {
        val session = TypelessPressSession()
        val effects = mutableListOf<SessionEffect>()
        effects += session.remoteStart()
        effects += session.audio(shortArrayOf(0, 300))
        effects += session.pushTime(80)
        assertEquals(TypelessPhase.WAITING_CUE, session.phase)
        assertTrue(effects.none { it is SessionEffect.Pcm })
        effects += session.remoteStop()
        effects += session.pushTime(450)
        effects += session.pushTime(250 + 80)
        effects += session.pushTime(80)
        assertEquals(TypelessPhase.IDLE, session.phase)
        val pcm = effects.filterIsInstance<SessionEffect.Pcm>().fold(ShortArray(0)) { acc, item -> acc + item.samples }
        val speech = StreamingResampler(16_000, 48_000).let { it.process(shortArrayOf(0, 300)) + it.flush() }
        assertArrayEquals(speech, pcm.copyOf(speech.size))
        assertTrue(pcm.drop(speech.size).all { it == 0.toShort() })
        assertEquals(12_000, pcm.size - speech.size)
        val keyGroups = effects.filterIsInstance<SessionEffect.Keys>()
        assertEquals(4, keyGroups.size)
        assertTrue(keyGroups.all { group -> group.keys.all { !it.function } })
        assertEquals(MacKey.F19, keyGroups[0].keys.last().code)
        assertFalse(keyGroups[0].keys.last().down.not())
        assertEquals(MacKey.F19, keyGroups[2].keys.last().code)
    }

    @Test
    fun virtualMicPrefersOpenRemoteAndNeverASpeaker() {
        val openInput = AudioEndpoint(VirtualMic.OPEN_REMOTE_INPUT_UID, VirtualMic.OPEN_REMOTE_INPUT_NAME, 2, 0)
        val openOutput = AudioEndpoint(VirtualMic.OPEN_REMOTE_OUTPUT_UID, VirtualMic.OPEN_REMOTE_OUTPUT_NAME, 0, 2)
        val blackHole = AudioEndpoint(VirtualMic.BLACKHOLE_UID, VirtualMic.BLACKHOLE_NAME, 2, 2)
        val speaker = AudioEndpoint("BuiltInSpeakerDevice", "MacBook Speakers", 0, 2)
        val sixteen = AudioEndpoint("BlackHole16ch_UID", "BlackHole 16ch", 16, 16)
        val chosen = VirtualMic.select(listOf(speaker, sixteen, blackHole, openInput, openOutput))
        assertTrue(chosen is SinkChoice.OpenRemoteAudio)
        assertEquals(VirtualMic.OPEN_REMOTE_OUTPUT_UID, (chosen as SinkChoice.OpenRemoteAudio).outputUid)
        val fallback = VirtualMic.select(listOf(speaker, sixteen, blackHole))
        assertEquals(VirtualMic.BLACKHOLE_UID, (fallback as SinkChoice.BlackHole2ch).outputUid)
        assertTrue(VirtualMic.select(listOf(speaker, sixteen)) is SinkChoice.Missing)
        assertTrue(VirtualMic.select(listOf(openInput, speaker)) is SinkChoice.Missing)
    }

    @Test
    fun hidIsolationSwallowsRemoteKeysOnly() {
        val uu = setOf(HidPolicy.UU_PACKAGE)
        assertTrue(HidPolicy.shouldConsume(HidMatch.EXACT, HidPolicy.KEYCODE_F5, emptySet(), voiceHoldActive = false))
        assertFalse(HidPolicy.shouldConsume(HidMatch.EXACT, 19, emptySet(), voiceHoldActive = false))
        assertTrue(HidPolicy.shouldConsume(HidMatch.EXACT, 19, uu, voiceHoldActive = false))
        assertTrue(HidPolicy.shouldConsume(HidMatch.ADDRESS, 19, emptySet(), voiceHoldActive = true))
        assertTrue(HidPolicy.shouldConsume(HidMatch.NAME_ONLY, HidPolicy.KEYCODE_F5, uu, voiceHoldActive = true))
        assertFalse(HidPolicy.shouldConsume(HidMatch.NAME_ONLY, 19, uu, voiceHoldActive = true))
        assertFalse(HidPolicy.shouldConsume(HidMatch.UNRELATED, HidPolicy.KEYCODE_F5, uu, voiceHoldActive = true))
        assertTrue(HidPolicy.nameLooksLikeRc003("Xiaomi RC003"))
        assertFalse(HidPolicy.nameLooksLikeRc003("Logitech Keyboard"))
        assertTrue(RemotePicker.select(listOf(BondedHint("aa", "RC003", true))) is RemotePick.One)
        val two = RemotePicker.select(listOf(BondedHint("aa", "RC003", true), BondedHint("bb", "MIOM RC003", true)))
        assertTrue(two is RemotePick.Choose)
        assertTrue(RemotePicker.select(listOf(BondedHint("aa", "AirPods", true))) is RemotePick.Choose)
        assertTrue(RemotePicker.select(emptyList()) is RemotePick.None)
    }
}
