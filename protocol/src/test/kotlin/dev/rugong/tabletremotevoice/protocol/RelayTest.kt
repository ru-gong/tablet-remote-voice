// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.protocol

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RelayTest {
    @Test
    fun authFrameAndToken() {
        val encoded = RelayCodec.encode(RelayMessage.Auth(RelayRole.TABLET, "secret"))
        assertArrayEquals(
            byteArrayOf(
                0x52, 0x4C, 0x59, 0x31, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x07,
                0x01, 0x73, 0x65, 0x63, 0x72, 0x65, 0x74,
            ),
            encoded,
        )
        val decoded = RelayCodec.decodeOne(encoded) as RelayDecode.One
        val auth = decoded.message as RelayMessage.Auth
        assertEquals(RelayRole.TABLET, auth.role)
        assertEquals("secret", auth.token)
        assertTrue(RelayCodec.tokenMatches("secret", "secret"))
        assertFalse(RelayCodec.tokenMatches("secret", "secre"))
        assertFalse(RelayCodec.tokenMatches("secret", ""))
        assertEquals(RelayDecode.Incomplete, RelayCodec.decodeOne(encoded.copyOf(4)))
        val bad = encoded.copyOf()
        bad[0] = 0
        assertTrue(RelayCodec.decodeOne(bad) is RelayDecode.Invalid)
    }

    @Test
    fun roomRejectsBadTokenAndForwardsOnlyAfterPairing() {
        val room = RelayRoom("desk-token")
        assertTrue(room.admit(RelayRole.TABLET, "nope") is RoomEffect.Reject)
        assertFalse(room.paired())
        val voice = StreamCodec.encode(StreamMessage.Start(1, 16_000, 1))
        assertTrue(room.forward(RelayRole.TABLET, voice) is RoomEffect.Reject)
        assertTrue(room.admit(RelayRole.TABLET, "desk-token") is RoomEffect.Accept)
        assertEquals(RoomEffect.DropNoPeer, room.forward(RelayRole.TABLET, voice))
        assertEquals(1, room.dropped)
        assertTrue(room.admit(RelayRole.MAC, "desk-token") is RoomEffect.Accept)
        assertTrue(room.paired())
        val forwarded = room.forward(RelayRole.TABLET, voice) as RoomEffect.Forward
        assertEquals(RelayRole.MAC, forwarded.to)
        assertArrayEquals(voice, forwarded.packet)
        val stop = StreamCodec.encode(StreamMessage.Stop(1, 4))
        val end = room.forward(RelayRole.TABLET, stop) as RoomEffect.Forward
        assertArrayEquals(stop, end.packet)
        assertFalse(RelayPolicy.persistsToDisk)
        assertNull(RelayPolicy.audioSink())
    }

    @Test
    fun dataRoundTripWrapsVoiceFrames() {
        val pcm = StreamCodec.encode(StreamMessage.Audio(3, 16_000, 1, shortArrayOf(1, -2, 3)))
        val wrapped = RelayCodec.encode(RelayMessage.Data(pcm))
        val decoded = (RelayCodec.decodeOne(wrapped) as RelayDecode.One).message as RelayMessage.Data
        assertArrayEquals(pcm, decoded.packet)
        val inner = StreamCodec.decodeOne(decoded.packet) as FrameDecode.One
        assertArrayEquals(shortArrayOf(1, -2, 3), (inner.message as StreamMessage.Audio).pcm)
    }

    @Test
    fun cellularAndVpnUseRelayAndRememberedLanIsNotRedialed() {
        val home = LocalLink(LinkTransport.WIFI, "192.168.0.20", 24, "AA:AA:AA:AA:AA:01")
        val remembered = LiveBeacon("192.168.0.50", "BB:BB:BB:BB:BB:02", 47731)
        val cached = LanPolicy.decide(home, remembered, fromMulticastThisSession = false)
        assertEquals(LanDecision.CACHED_ADDRESS_REFUSED, cached)
        assertTrue(LanPolicy.addressesToDial(cached, remembered).isEmpty())
        assertEquals(AudioPath.RELAY, PathChoice.choose(lanConnected = false, relayConnected = true, transport = LinkTransport.CELLULAR))
        assertEquals(AudioPath.NONE, PathChoice.choose(lanConnected = true, relayConnected = false, transport = LinkTransport.CELLULAR))
        assertEquals(AudioPath.RELAY, PathChoice.choose(lanConnected = true, relayConnected = true, transport = LinkTransport.VPN))
        assertEquals(AudioPath.LAN, PathChoice.choose(lanConnected = true, relayConnected = true, transport = LinkTransport.WIFI))
        assertEquals(AudioPath.RELAY, PathChoice.choose(lanConnected = false, relayConnected = true, transport = LinkTransport.WIFI))
        val blank = RelaySettings(host = RelayCodec.EXAMPLE_HOST, port = RelayCodec.DEFAULT_PORT, token = "")
        assertFalse(blank.configured)
        assertTrue(blank.describe().contains("未配置"))
        assertTrue(RelaySettings("47.107.156.105", 47631, "local-only").configured)
    }

    @Test
    fun halfOpenWriteIsNotStillConnected() {
        assertFalse(RelayLiveness.writeStalled(0L, 20_000L))
        assertFalse(RelayLiveness.writeStalled(1_000L, 1_000L + RelayLiveness.WRITE_STALL_MS - 1))
        assertTrue(RelayLiveness.writeStalled(1_000L, 1_000L + RelayLiveness.WRITE_STALL_MS))
        assertTrue(RelayLiveness.RETRY_STATUS.contains("正在重连"))
        assertFalse(RelayLiveness.RETRY_STATUS.contains("已连上"))
    }
}
