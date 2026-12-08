// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.protocol

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AtvvTest {
    private val fallback = byteArrayOf(0x0B, 1, 0, 0, 3, 0, 120, 0, 0)
    private val standard = byteArrayOf(0x0B, 1, 0, 2, 3, 0, 120, 0, 0)

    @Test
    fun privilegedNotifyIsAHardLimitAndTabletMicIsTheFallback() {
        assertEquals(Atvv.SERVICE_UUID, AtvvSubscribe.RESTRICTED_NOTE)
        val denied = AtvvSubscribe.afterFailure(attempt = 0, privileged = true)
        assertFalse(denied.refreshAndRetry)
        assertTrue(denied.message.contains("BLUETOOTH_PRIVILEGED"))
        assertTrue(denied.message.contains("AB5E0001"))
        assertTrue(denied.message.contains("平板麦克风"))
        assertFalse(denied.message.contains("马上再点"))
        assertFalse(AtvvSubscribe.afterFailure(attempt = 1, privileged = true).refreshAndRetry)
        assertFalse(AtvvSubscribe.afterFailure(attempt = 0, privileged = false).refreshAndRetry)
        assertTrue(AtvvSubscribe.isPrivilegedDenial("Neither user 10277 nor current process has android.permission.BLUETOOTH_PRIVILEGED"))
        assertFalse(AtvvSubscribe.isPrivilegedDenial("status 133"))
        assertEquals(VoiceSource.REMOTE_ATVV, VoiceInput.source(atvvReady = true, fallbackEnabled = true))
        assertEquals(VoiceSource.TABLET_MIC, VoiceInput.source(atvvReady = false, fallbackEnabled = true))
        assertEquals(VoiceSource.NONE, VoiceInput.source(atvvReady = false, fallbackEnabled = false))
        val mic = VoiceSource.TABLET_MIC
        assertEquals(TalkEdge.START, VoiceInput.talkEdge(HidPolicy.KEYCODE_F5, keyUp = false, repeatCount = 0, fromRemote = true, source = mic))
        assertEquals(TalkEdge.STOP, VoiceInput.talkEdge(HidPolicy.KEYCODE_F5, keyUp = true, repeatCount = 0, fromRemote = true, source = mic))
        assertNull(VoiceInput.talkEdge(HidPolicy.KEYCODE_F5, keyUp = false, repeatCount = 1, fromRemote = true, source = mic))
        assertNull(VoiceInput.talkEdge(HidPolicy.KEYCODE_F5, keyUp = false, repeatCount = 0, fromRemote = false, source = mic))
        assertNull(VoiceInput.talkEdge(19, keyUp = false, repeatCount = 0, fromRemote = true, source = mic))
        assertNull(VoiceInput.talkEdge(HidPolicy.KEYCODE_F5, keyUp = false, repeatCount = 0, fromRemote = true, source = VoiceSource.REMOTE_ATVV))
    }

    @Test
    fun capabilityRequestAndLayouts() {
        assertArrayEquals(byteArrayOf(0x0A, 1, 0, 0, 3, 3), Atvv.GET_CAPS)
        assertArrayEquals(byteArrayOf(0x0C, 0), Atvv.MIC_OPEN)
        assertArrayEquals(byteArrayOf(13, 42), Atvv.micClose(42))
        assertTrue(Atvv.validCapabilities(fallback))
        assertTrue(Atvv.validCapabilities(standard))
        assertEquals(89, ImaAdpcmDecoder.STEPS.size)
        assertEquals(32767, ImaAdpcmDecoder.STEPS.last())
    }

    @Test
    fun oneByteMutationsAndTruncationRejected() {
        for (supported in listOf(fallback, standard)) {
            for (index in supported.indices) {
                val mutated = supported.copyOf()
                mutated[index] = (mutated[index].toInt() xor 0x01).toByte()
                assertFalse(Atvv.validCapabilities(mutated), "index $index")
            }
        }
        assertFalse(Atvv.validCapabilities(standard.copyOf(7)))
        assertFalse(Atvv.validCapabilities(byteArrayOf(0x0B, 1, 0, 1, 3, 0, 120, 0, 0)))
        assertFalse(Atvv.validCapabilities(byteArrayOf(0x0B, 1, 0, 2, 3, 0, 0, 0, 0)))
        assertFalse(Atvv.validCapabilities(byteArrayOf(0x0B, 2, 0, 2, 3, 0, 120, 0, 0)))
        assertFalse(Atvv.validCapabilities(byteArrayOf()))
        assertFalse(Atvv.validCapabilities(standard + byteArrayOf(0)))
    }

    @Test
    fun handshakeWaitsForBothChannels() {
        val handshake = VoiceHandshake(audioEnabled = true)
        assertFalse(handshake.confirm(VoiceHandshake.Channel.CONTROL))
        assertFalse(handshake.confirm(VoiceHandshake.Channel.CONTROL))
        assertTrue(handshake.confirm(VoiceHandshake.Channel.AUDIO))
        assertTrue(handshake.notificationsReady && handshake.capabilitiesRequested)
        assertFalse(handshake.confirm(VoiceHandshake.Channel.AUDIO))
    }

    @Test
    fun handshakeOrderIndependentAndButtonOnlyIgnoresAudio() {
        val reverse = VoiceHandshake(audioEnabled = true)
        assertFalse(reverse.confirm(VoiceHandshake.Channel.AUDIO))
        assertTrue(reverse.confirm(VoiceHandshake.Channel.CONTROL))
        val buttons = VoiceHandshake(audioEnabled = false)
        assertFalse(buttons.confirm(VoiceHandshake.Channel.AUDIO))
        assertTrue(buttons.confirm(VoiceHandshake.Channel.CONTROL))
    }

    @Test
    fun holdPressStartRelease() {
        val hold = VoiceHold(audioEnabled = true)
        assertEquals(
            listOf(VoiceHoldAction.button(true), VoiceHoldAction.beginHold, VoiceHoldAction.openMicrophone),
            hold.control(byteArrayOf(0x08)),
        )
        assertEquals(listOf(VoiceHoldAction.streamStarted), hold.control(byteArrayOf(0x04, 0, 2, 7)))
        assertTrue(hold.control(byteArrayOf(0x04, 0, 2, 7)).isEmpty())
        assertEquals(
            listOf(VoiceHoldAction.button(false), VoiceHoldAction.streamEnded, VoiceHoldAction.closeMicrophone(7)),
            hold.control(byteArrayOf(0x00)),
        )
        assertFalse(hold.held)
        assertFalse(hold.streaming)
    }

    @Test
    fun physicalStartWithoutPressAndSessionChange() {
        val started = VoiceHold(audioEnabled = true)
        val actions = started.control(byteArrayOf(0x04, 0, 2, 3))
        assertTrue(VoiceHoldAction.button(true) in actions)
        assertTrue(VoiceHoldAction.beginHold in actions)
        assertTrue(VoiceHoldAction.streamStarted in actions)
        assertTrue(VoiceHoldAction.openMicrophone in actions)
        val hold = VoiceHold(audioEnabled = true)
        hold.control(byteArrayOf(0x08))
        hold.control(byteArrayOf(0x04, 0, 2, 7))
        assertTrue(hold.control(byteArrayOf(0x04, 0, 2, 9)).isEmpty())
        assertEquals(9, hold.sessionId)
        assertTrue(hold.streaming)
        val badCodec = VoiceHold(audioEnabled = true)
        badCodec.control(byteArrayOf(0x08))
        assertEquals(HoldKind.FAILURE, badCodec.control(byteArrayOf(0x04, 0, 9, 7)).single().kind)
        assertTrue(badCodec.microphoneMayBeOpen)
    }

    @Test
    fun audioStartWithoutPressStillOpensMic() {
        val hold = VoiceHold(audioEnabled = true)
        assertEquals(
            listOf(
                VoiceHoldAction.button(true),
                VoiceHoldAction.beginHold,
                VoiceHoldAction.openMicrophone,
                VoiceHoldAction.streamStarted,
            ),
            hold.control(byteArrayOf(0x04, 0x03, 0x02, 0x07)),
        )
        assertEquals(7, hold.sessionId)
        assertTrue(hold.control(byteArrayOf(0x04, 0x00, 0x02, 0x00)).isEmpty())
        assertEquals(0, hold.sessionId)
        assertTrue(hold.streaming)
        assertEquals(
            listOf(VoiceHoldAction.button(false), VoiceHoldAction.streamEnded, VoiceHoldAction.closeMicrophone(0)),
            hold.control(byteArrayOf(0x00)),
        )
        assertEquals("127.0.0.1", ShellLink.HOST)
        assertEquals(14764, ShellLink.PORT)
    }

    @Test
    fun buttonOnlyStillClosesRemoteOpenedMic() {
        val hold = VoiceHold(audioEnabled = false)
        assertEquals(
            listOf(VoiceHoldAction.button(true), VoiceHoldAction.beginHold),
            hold.control(byteArrayOf(0x08)),
        )
        assertTrue(hold.control(byteArrayOf(0x04, 0, 2, 1)).isEmpty())
        assertEquals(
            listOf(VoiceHoldAction.button(false), VoiceHoldAction.streamEnded, VoiceHoldAction.closeMicrophone(1)),
            hold.control(byteArrayOf(0x00)),
        )
        assertTrue(VoiceHold(audioEnabled = true).control(ByteArray(65)).first().kind == HoldKind.FAILURE)
        assertTrue(VoiceHold(audioEnabled = true).control(byteArrayOf(0x00)).isEmpty())
    }

    @Test
    fun silentFrameAndKnownVectors() {
        val silent = ImaAdpcmDecoder().decode(ByteArray(120))
        assertEquals(240, silent.size)
        assertTrue(silent.all { it == 0.toShort() })
        val loud = ImaAdpcmDecoder().apply { reset(32767, 88) }.decode(byteArrayOf(0x77, 0x77, 0x77, 0x77))
        assertTrue(loud.all { it == 32767.toShort() })
        val pattern = ImaAdpcmDecoder().decode(byteArrayOf(0x10, 0x21, 0x48, 0x7F, 0x08, 0x90.toByte()))
        assertArrayEquals(shortArrayOf(1, 1, 4, 5, 12, 11, 26, -5, -1, -5, -15, -12), pattern)
    }

    @Test
    fun syncAndPartialFrames() {
        val pcm = VoicePcm()
        assertThrows(VoiceProtocolException::class.java) { pcm.synchronize(byteArrayOf(0x0A, 0, 0, 0, 0, 0)) }
        assertThrows(VoiceProtocolException::class.java) { pcm.synchronize(byteArrayOf(0x0A, 0, 0, 0, 0, 0, 89)) }
        assertTrue(pcm.decode(ByteArray(60)).isEmpty())
        assertEquals(60, pcm.pendingCount)
        pcm.synchronize(byteArrayOf(0x0A, 0, 0, 0, 0x12, 0x34, 10))
        assertEquals(0, pcm.pendingCount)
        val raw = ByteArray(120) { ((it * 17 + 3) and 0xFF).toByte() }
        val frame = pcm.decode(raw).single()
        assertEquals(240, frame.size)
        assertEquals(240, pcm.sampleCount)
        assertEquals(4662, frame[0].toInt())
        assertEquals(4676, frame[1].toInt())
        assertEquals(4098, frame[frame.size - 8].toInt())
        assertEquals(-32768, frame.last().toInt())
    }

    @Test
    fun fastPathRemainderAndOversizedPacket() {
        val pcm = VoicePcm()
        val frames = pcm.decode(ByteArray(120 * 3 + 17))
        assertEquals(3, frames.size)
        assertEquals(17, pcm.pendingCount)
        assertEquals(720, pcm.sampleCount)
        val rest = pcm.decode(ByteArray(103))
        assertEquals(1, rest.size)
        assertEquals(0, pcm.pendingCount)
        assertThrows(VoiceProtocolException::class.java) { VoicePcm().decode(ByteArray(4097)) }
    }

    @Test
    fun receiptCountsSilentFrameAndEarlyBufferCaps() {
        val receipt = AudioReceipt()
        receipt.resetHold()
        receipt.startStreaming()
        assertTrue(receipt.enqueued(ImaAdpcmDecoder().decode(ByteArray(120)).size))
        assertEquals(1, receipt.frames)
        val early = EarlyAudioBuffer()
        assertTrue(early.append(ByteArray(1000)))
        assertFalse(early.append(ByteArray(1000)))
        assertEquals(1000, early.take().size)
        assertEquals(0, early.size)
    }
}
