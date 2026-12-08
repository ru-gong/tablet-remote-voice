// SPDX-License-Identifier: GPL-3.0-only

import XCTest
@testable import TabletVoiceCore

final class CoreTests: XCTestCase {
    func testFramingRoundTripAndPingHeader() {
        let ping = StreamCodec.encode(.ping)
        XCTAssertEqual(ping, [0x52, 0x43, 0x56, 0x31, 0x01, 0x06, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00])
        let id = Array(0..<16).map { UInt8($0) }
        let mac: [UInt8] = [0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0x01]
        let hello = StreamMessage.hello(verdict: .accepted, installationId: id, gatewayMac: mac, software: "A.7.0.6", name: "平板")
        guard case let .one(.hello(_, _, decodedMac, software, name), _) = StreamCodec.decodeOne(StreamCodec.encode(hello)) else {
            return XCTFail("hello")
        }
        XCTAssertEqual(decodedMac, mac)
        XCTAssertEqual(software, "A.7.0.6")
        XCTAssertEqual(name, "平板")
        let audio = StreamMessage.audio(sequence: 7, sampleRate: 16_000, channels: 1, pcm: [0x0102])
        let encoded = StreamCodec.encode(audio)
        guard case let .one(.audio(sequence, _, _, pcm), _) = StreamCodec.decodeOne(encoded) else { return XCTFail("audio") }
        XCTAssertEqual(sequence, 7)
        XCTAssertEqual(pcm, [0x0102])
        let beacon = DiscoveryCodec.Packet(type: DiscoveryCodec.beacon, gatewayMac: mac, tcpPort: 51234, id: id, name: "Eric的Mac")
        XCTAssertEqual(DiscoveryCodec.decode(DiscoveryCodec.encode(beacon))?.name, "Eric的Mac")
        XCTAssertEqual(DiscoveryCodec.group, "239.255.42.31")
        if case .incomplete = StreamCodec.decodeOne(Array(encoded.prefix(4))) {} else { XCTFail("partial") }
        XCTAssertFalse(AudioRetention.persistsToDisk)
        let keyFrame = StreamMessage.keys([
            MappedEvent(kind: .keyboard, down: true, code: ConfirmEnterMac.returnKey, flags: 0),
            MappedEvent(kind: .keyboard, down: false, code: ConfirmEnterMac.returnKey, flags: 0),
        ])
        guard case let .one(.keys(events), _) = StreamCodec.decodeOne(StreamCodec.encode(keyFrame)) else {
            return XCTFail("keys")
        }
        XCTAssertEqual(events.count, 2)
        XCTAssertEqual(events[0].code, 36)
        XCTAssertTrue(events[0].down)
        XCTAssertFalse(events[1].down)
        // Non-Return mapped codes must still round-trip at the codec layer; App ignores them.
        let other = StreamMessage.keys([MappedEvent(kind: .keyboard, down: true, code: 0x00, flags: 0)])
        guard case let .one(.keys(otherEvents), _) = StreamCodec.decodeOne(StreamCodec.encode(other)) else {
            return XCTFail("other keys")
        }
        XCTAssertEqual(otherEvents[0].code, 0)
    }

    func testCrossSiteLanAndRelay() {
        let home = LocalLink(transport: .wifi, ipv4: "192.168.0.20", prefixLength: 24, gatewayMac: "AA:AA:AA:AA:AA:01")
        let office = LocalLink(transport: .wifi, ipv4: "192.168.0.20", prefixLength: 24, gatewayMac: "aa-aa-aa-aa-aa-02")
        let beacon = LiveBeacon(sourceIpv4: "192.168.0.50", gatewayMac: "AA:AA:AA:AA:AA:01", tcpPort: 47731)
        XCTAssertEqual(LanPolicy.decide(home, beacon, fromMulticastThisSession: true), .allow)
        XCTAssertEqual(LanPolicy.addressesToDial(.allow, beacon), ["192.168.0.50"])
        XCTAssertEqual(LanPolicy.decide(office, beacon, fromMulticastThisSession: true), .crossSite)
        XCTAssertEqual(LanPolicy.decide(home, beacon, fromMulticastThisSession: false), .cachedAddressRefused)
        XCTAssertTrue(LanPolicy.addressesToDial(.crossSite, beacon).isEmpty)
        XCTAssertNil(LanPolicy.RememberedPeer(receiverId: "id", displayName: "Eric 的 Mac", siteGatewayMac: "AA:AA:AA:AA:AA:01").dialAddress)
        XCTAssertEqual(LanPolicy.decide(LocalLink(transport: .cellular, ipv4: nil, prefixLength: nil, gatewayMac: nil), beacon, fromMulticastThisSession: true), .cellularNeedsRelay)
        XCTAssertEqual(LanPolicy.decide(LocalLink(transport: .vpn, ipv4: home.ipv4, prefixLength: 24, gatewayMac: home.gatewayMac), beacon, fromMulticastThisSession: true), .vpnNotLan)
        XCTAssertFalse(RelayPolicy.persistsToDisk)
        XCTAssertNil(RelayPolicy.audioSink())
        XCTAssertEqual(PathChoice.choose(lanConnected: false, relayConnected: true, transport: .cellular), .relay)
        XCTAssertEqual(PathChoice.choose(lanConnected: true, relayConnected: true, transport: .vpn), .relay)
        XCTAssertEqual(PathChoice.choose(lanConnected: true, relayConnected: true, transport: .wifi), .lan)
        XCTAssertFalse(RelaySettings(host: RelayCodec.exampleHost, port: RelayCodec.defaultPort, token: "").configured)
        let auth = RelayCodec.encode(.auth(role: .tablet, token: "secret"))
        XCTAssertEqual(auth, [0x52, 0x4C, 0x59, 0x31, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x07, 0x01, 0x73, 0x65, 0x63, 0x72, 0x65, 0x74])
        let voice = StreamCodec.encode(.start(atvvSession: 7, sampleRate: 16_000, channels: 1))
        guard case let .one(.data(packet), _) = RelayCodec.decodeOne(RelayCodec.encode(.data(packet: voice))) else {
            return XCTFail("relay data")
        }
        XCTAssertEqual(packet, voice)
    }

    func testIdentityAndRouteText() {
        let pnp = PnpIdentity.parse([0x01, 0x17, 0x27, 0xB8, 0x32, 0xA4, 0x00])
        XCTAssertEqual(pnp, PnpIdentity(vendorIdSource: 1, vendorId: 0x2717, productId: 0x32B8, productVersion: 0x00A4))
        let accepted = Rc003Profile.classify(Rc003Profile.accepted)
        XCTAssertEqual(accepted.verdict, .accepted)
        var rejected = Rc003Profile.accepted
        rejected.software = "A.7.0.7"
        let decision = Rc003Profile.classify(rejected)
        XCTAssertEqual(decision.verdict, .rejectedA707)
        XCTAssertFalse(decision.mayOpenMicrophone)
        XCTAssertTrue(decision.message.contains("未验证") || decision.message.contains("Issue #1"))
        XCTAssertEqual(Rc003Profile.classify(rejected, allowUnverifiedA707: true).verdict, .diagnosticA707)
        let route = """
           gateway: 192.168.0.1
        """
        XCTAssertEqual(RouteText.gateway(from: route), "192.168.0.1")
        XCTAssertEqual(RouteText.interfaceName(from: "interface: en0\n"), "en0")
        let arp = "? (192.168.0.1) at aa:bb:cc:dd:ee:ff on en0 ifscope [ethernet]\n"
        XCTAssertEqual(RouteText.arpMac(from: arp, ip: "192.168.0.1"), "AA:BB:CC:DD:EE:FF")
    }

    func testResampleCueAndVirtualMic() {
        let up = StreamingResampler(from: 16_000, to: 48_000)
        XCTAssertEqual(up.process([0, 300]) + up.flush(), [0, 100, 200, 300, 300, 300])
        let wide = StreamingResampler(from: 16_000, to: 44_100)
        let constant = [Int16](repeating: 1000, count: 160)
        XCTAssertEqual((wide.process(constant) + wide.flush()).count, 441)
        XCTAssertTrue((wide.process([])).isEmpty)
        let rendered = StreamingResampler(from: 16_000, to: 44_100)
        XCTAssertTrue((rendered.process(constant) + rendered.flush()).allSatisfy { $0 == 1000 })
        let keys = TypelessChord.press() + TypelessChord.release()
        XCTAssertTrue(keys.allSatisfy { !$0.function })
        XCTAssertEqual(keys.count, 2)
        XCTAssertEqual(keys[0].code, .rightOption)
        XCTAssertTrue(keys[0].down)
        XCTAssertTrue(keys[0].option)
        XCTAssertTrue(keys[0].rightAlternate)
        XCTAssertEqual(keys[1].code, .rightOption)
        XCTAssertFalse(keys[1].down)
        XCTAssertEqual(MacKey.rightOption.rawValue, 0x3D)
        XCTAssertEqual(ConfirmEnterMac.returnKey, 36)
        XCTAssertFalse(SystemAudioPolicy.mayChangeDefaultInput)
        XCTAssertFalse(SystemAudioPolicy.mayChangeDefaultOutput)
        let session = TypelessPressSession()
        var effects = session.remoteStart()
        effects += session.audio([0, 300])
        effects += session.pushTime(80)
        XCTAssertEqual(session.phase, .waitingCue)
        XCTAssertFalse(effects.contains { if case .pcm = $0 { return true } else { return false } })
        effects += session.remoteStop()
        effects += session.pushTime(450)
        effects += session.pushTime(250 + 80)
        effects += session.pushTime(80)
        XCTAssertEqual(session.phase, .idle)
        let pcm = effects.reduce(into: [Int16]()) { acc, effect in
            if case let .pcm(samples) = effect { acc.append(contentsOf: samples) }
        }
        let reference = StreamingResampler(from: 16_000, to: 48_000)
        let speech = reference.process([0, 300]) + reference.flush()
        XCTAssertEqual(Array(pcm.prefix(speech.count)), speech)
        XCTAssertTrue(pcm.dropFirst(speech.count).allSatisfy { $0 == 0 })
        XCTAssertEqual(pcm.count - speech.count, 12_000)
        let input = AudioEndpoint(uid: VirtualMic.openRemoteInputUID, name: VirtualMic.openRemoteInputName, inputChannels: 2, outputChannels: 0)
        let output = AudioEndpoint(uid: VirtualMic.openRemoteOutputUID, name: VirtualMic.openRemoteOutputName, inputChannels: 0, outputChannels: 2)
        let blackHole = AudioEndpoint(uid: VirtualMic.blackHoleUID, name: VirtualMic.blackHoleName, inputChannels: 2, outputChannels: 2)
        let speaker = AudioEndpoint(uid: "BuiltInSpeakerDevice", name: "MacBook Speakers", inputChannels: 0, outputChannels: 2)
        guard case let .openRemoteAudio(outputUid, _, _) = VirtualMic.select([speaker, blackHole, input, output]) else {
            return XCTFail("open remote")
        }
        XCTAssertEqual(outputUid, VirtualMic.openRemoteOutputUID)
        guard case let .blackHole2ch(uid, _) = VirtualMic.select([speaker, blackHole]) else { return XCTFail("blackhole") }
        XCTAssertEqual(uid, VirtualMic.blackHoleUID)
        XCTAssertEqual(VirtualMic.select([speaker]), .missing)
    }
}
