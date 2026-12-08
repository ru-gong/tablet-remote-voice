// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.protocol

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class IdentityLanStreamTest {
    @Test
    fun acceptsOnlyExactA706AndNamesA707() {
        val pnp = PnpIdentity.parse(byteArrayOf(0x01, 0x17, 0x27, 0xb8.toByte(), 0x32, 0xa4.toByte(), 0x00))
        assertEquals(PnpIdentity(1, 0x2717, 0x32B8, 0x00A4), pnp)
        val accepted = RemoteIdentity.fromGatt("MIOM ", "RC003", "V2.0\n", "2671", "A.7.0.6", pnp)!!
        assertEquals(IdentityVerdict.ACCEPTED, Rc003Profile.classify(accepted).verdict)
        val rejected = accepted.copy(software = "A.7.0.7")
        val decision = Rc003Profile.classify(rejected)
        assertEquals(IdentityVerdict.REJECTED_A707, decision.verdict)
        assertFalse(decision.mayOpenMicrophone)
        assertTrue(decision.message.contains("Issue #1"))
        assertTrue(decision.message.contains("未验证"))
        val diagnostic = Rc003Profile.classify(rejected, allowUnverifiedA707 = true)
        assertEquals(IdentityVerdict.DIAGNOSTIC_A707, diagnostic.verdict)
        assertTrue(diagnostic.mayOpenMicrophone)
        assertTrue(diagnostic.message.contains("未验证"))
        assertEquals(IdentityVerdict.UNSUPPORTED, Rc003Profile.classify(accepted.copy(software = "A.7.0.8")).verdict)
        assertEquals(IdentityVerdict.UNSUPPORTED, Rc003Profile.classify(rejected.copy(pnp = null)).verdict)
        assertNull(RemoteIdentity.fromGatt("MIOM", null, "V2.0", "2671", "A.7.0.6", pnp))
    }

    @Test
    fun sameSubnetDifferentSiteIsNotDialed() {
        val home = link("AA:AA:AA:AA:AA:01")
        val office = link("aa-aa-aa-aa-aa-02")
        val beacon = LiveBeacon("192.168.0.50", "AA:AA:AA:AA:AA:01", 47731)
        assertEquals(LanDecision.ALLOW, LanPolicy.decide(home, beacon, fromMulticastThisSession = true))
        assertEquals(listOf("192.168.0.50"), LanPolicy.addressesToDial(LanDecision.ALLOW, beacon))
        assertEquals(LanDecision.CROSS_SITE, LanPolicy.decide(office, beacon, fromMulticastThisSession = true))
        assertEquals(
            LanDecision.CACHED_ADDRESS_REFUSED,
            LanPolicy.decide(home, beacon, fromMulticastThisSession = false),
        )
        assertTrue(LanPolicy.addressesToDial(LanDecision.CROSS_SITE, beacon).isEmpty())
        assertTrue(LanPolicy.addressesToDial(LanDecision.CACHED_ADDRESS_REFUSED, beacon).isEmpty())
        assertNull(LanPolicy.RememberedPeer("id", "Eric 的 Mac", "AA:AA:AA:AA:AA:01").dialAddress)
        val cellular = home.copy(transport = LinkTransport.CELLULAR)
        assertEquals(LanDecision.CELLULAR_NEEDS_RELAY, LanPolicy.decide(cellular, beacon, true))
        assertEquals(LanDecision.VPN_NOT_LAN, LanPolicy.decide(home.copy(transport = LinkTransport.VPN), beacon, true))
        assertEquals(LanDecision.GATEWAY_UNKNOWN, LanPolicy.decide(home.copy(gatewayMac = null), beacon, true))
        assertEquals(LanDecision.NOT_ON_LINK, LanPolicy.decide(home, beacon.copy(sourceIpv4 = "10.1.2.3"), true))
        assertEquals(LanDecision.NOT_UNICAST, LanPolicy.decide(home, beacon.copy(sourceIpv4 = "239.255.42.31"), true))
        assertFalse(LanPolicy.acceptIncoming(LinkTransport.CELLULAR, onLink = true, gatewaysMatch = true, probeSeenThisSession = true))
        assertFalse(LanPolicy.acceptIncoming(LinkTransport.WIFI, onLink = true, gatewaysMatch = true, probeSeenThisSession = false))
        assertTrue(LanPolicy.acceptIncoming(LinkTransport.ETHERNET, onLink = true, gatewaysMatch = true, probeSeenThisSession = true))
    }

    @Test
    fun streamAndDiscoveryRoundTrip() {
        val id = ByteArray(16) { it.toByte() }
        val mac = byteArrayOf(0xaa.toByte(), 0xbb.toByte(), 0xcc.toByte(), 0xdd.toByte(), 0xee.toByte(), 0x01)
        val hello = StreamMessage.Hello(IdentityVerdict.ACCEPTED, id, mac, "A.7.0.6", "平板")
        val decoded = decodeAll(StreamCodec.encode(hello)).single() as StreamMessage.Hello
        assertEquals("A.7.0.6", decoded.software)
        assertEquals("平板", decoded.name)
        assertArrayEquals(mac, decoded.gatewayMac)
        val pcm = shortArrayOf(0, 300, -1)
        val audio = StreamMessage.Audio(7, 16_000, 1, pcm)
        val start = StreamMessage.Start(9, 16_000, 1)
        val stop = StreamMessage.Stop(9, 7)
        val ack = StreamMessage.HelloAck(id, 48_000, SinkKind.OPEN_REMOTE_AUDIO)
        val blob = StreamCodec.encode(start) + StreamCodec.encode(audio) + StreamCodec.encode(stop) + StreamCodec.encode(ack)
        val messages = decodeAll(blob)
        assertEquals(9, (messages[0] as StreamMessage.Start).atvvSession)
        assertArrayEquals(pcm, (messages[1] as StreamMessage.Audio).pcm)
        assertEquals(7L, (messages[2] as StreamMessage.Stop).lastSequence)
        assertEquals(48_000, (messages[3] as StreamMessage.HelloAck).playbackRate)
        assertEquals(FrameDecode.Incomplete, StreamCodec.decodeOne(blob.copyOf(4)))
        val bad = StreamCodec.encode(StreamMessage.Ping)
        bad[0] = 0
        assertTrue(StreamCodec.decodeOne(bad) is FrameDecode.Invalid)
        val beacon = DiscoveryCodec.Packet(DiscoveryCodec.BEACON, mac, 51234, id, "Eric的Mac")
        val packet = DiscoveryCodec.decode(DiscoveryCodec.encode(beacon))!!
        assertEquals(51234, packet.tcpPort)
        assertEquals("Eric的Mac", packet.name)
        assertEquals("239.255.42.31", DiscoveryCodec.GROUP)
        assertNull(DiscoveryCodec.decode(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun controlFrameIsKeptWhenAudioQueueIsFull() {
        val queue = OutboundQueue(capacity = 2)
        queue.offerAudio(byteArrayOf(1))
        queue.offerAudio(byteArrayOf(2))
        queue.offerAudio(byteArrayOf(3))
        queue.offerControl(byteArrayOf(9))
        assertEquals(2, queue.droppedAudio)
        assertArrayEquals(byteArrayOf(2), queue.poll())
        assertArrayEquals(byteArrayOf(9), queue.poll())
        assertFalse(AudioRetention.persistsToDisk)
    }

    private fun link(mac: String) = LocalLink(LinkTransport.WIFI, "192.168.0.20", 24, mac)

    private fun decodeAll(bytes: ByteArray): List<StreamMessage> {
        val out = mutableListOf<StreamMessage>()
        var offset = 0
        while (offset < bytes.size) {
            when (val decoded = StreamCodec.decodeOne(bytes.copyOfRange(offset, bytes.size))) {
                FrameDecode.Incomplete -> error("truncated")
                is FrameDecode.Invalid -> error(decoded.reason)
                is FrameDecode.One -> {
                    out += decoded.message
                    offset += decoded.consumed
                }
            }
        }
        return out
    }
}
