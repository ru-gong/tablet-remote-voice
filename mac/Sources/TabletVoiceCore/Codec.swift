// SPDX-License-Identifier: GPL-3.0-only

import Foundation

public enum StreamType: Int {
    case hello = 1, helloAck = 2, start = 3, audio = 4, stop = 5, ping = 6, pong = 7, keys = 8
}

public enum MappedKind: Int {
    case keyboard = 1
    case system = 2
}

public struct MappedEvent: Equatable {
    public var kind: MappedKind
    public var down: Bool
    public var code: Int
    public var flags: Int
    public init(kind: MappedKind, down: Bool, code: Int, flags: Int) {
        self.kind = kind
        self.down = down
        self.code = code
        self.flags = flags
    }
}

public enum SinkKind: Int {
    case openRemoteAudio = 1
    case blackHole2ch = 2
}

public enum IdentityVerdict: Int {
    case accepted = 1
    case diagnosticA707 = 2
    case rejectedA707 = 3
    case unsupported = 4
}

public enum StreamMessage: Equatable {
    case hello(verdict: IdentityVerdict, installationId: [UInt8], gatewayMac: [UInt8], software: String, name: String)
    case helloAck(receiverId: [UInt8], playbackRate: Int, sink: SinkKind)
    case start(atvvSession: Int, sampleRate: Int, channels: Int)
    case audio(sequence: UInt32, sampleRate: Int, channels: Int, pcm: [Int16])
    case stop(atvvSession: Int, lastSequence: UInt32)
    case keys([MappedEvent])
    case ping
    case pong
}

public enum FrameDecode {
    case incomplete
    case invalid(String)
    case one(StreamMessage, Int)
}

public enum StreamCodec {
    public static let magic: UInt32 = 0x52435631
    public static let version = 1
    public static let maxPayload = 16 * 1024
    public static let maxSamples = 2048

    public static func encode(_ message: StreamMessage) -> [UInt8] {
        let body = payload(message)
        precondition(body.count <= maxPayload)
        var out = [UInt8]()
        out.append(contentsOf: be32(magic))
        out.append(UInt8(version))
        out.append(UInt8(type(of: message).rawValue))
        out.append(contentsOf: be16(0))
        out.append(contentsOf: be32(UInt32(body.count)))
        out.append(contentsOf: body)
        return out
    }

    public static func decodeOne(_ buffer: [UInt8]) -> FrameDecode {
        if buffer.count < 12 { return .incomplete }
        let magicValue = read32(buffer, 0)
        if magicValue != magic { return .invalid("magic") }
        let versionValue = Int(buffer[4])
        let typeValue = Int(buffer[5])
        let length = Int(read32(buffer, 8))
        if versionValue != version { return .invalid("version") }
        if length < 0 || length > maxPayload { return .invalid("length") }
        if buffer.count < 12 + length { return .incomplete }
        guard let kind = StreamType(rawValue: typeValue) else { return .invalid("type") }
        let body = Array(buffer[12..<(12 + length)])
        guard let message = decodePayload(kind, body) else { return .invalid("payload") }
        return .one(message, 12 + length)
    }

    private static func type(of message: StreamMessage) -> StreamType {
        switch message {
        case .hello: return .hello
        case .helloAck: return .helloAck
        case .start: return .start
        case .audio: return .audio
        case .stop: return .stop
        case .keys: return .keys
        case .ping: return .ping
        case .pong: return .pong
        }
    }

    private static func payload(_ message: StreamMessage) -> [UInt8] {
        switch message {
        case let .hello(verdict, id, mac, software, name):
            let softwareBytes = Array(software.utf8)
            let nameBytes = Array(name.utf8)
            precondition(id.count == 16 && mac.count == 6)
            precondition((1...32).contains(softwareBytes.count) && (1...64).contains(nameBytes.count))
            var out = [UInt8(1), UInt8(verdict.rawValue)]
            out.append(contentsOf: id)
            out.append(contentsOf: mac)
            out.append(UInt8(softwareBytes.count))
            out.append(contentsOf: softwareBytes)
            out.append(contentsOf: be16(nameBytes.count))
            out.append(contentsOf: nameBytes)
            return out
        case let .helloAck(id, rate, sink):
            precondition(id.count == 16)
            precondition(rate == 16_000 || rate == 44_100 || rate == 48_000)
            var out = [UInt8(2)]
            out.append(contentsOf: id)
            out.append(contentsOf: be32(UInt32(rate)))
            out.append(UInt8(sink.rawValue))
            return out
        case let .start(session, rate, channels):
            precondition(rate == 16_000 && channels == 1)
            var out = [UInt8(session & 0xFF)]
            out.append(contentsOf: be32(UInt32(rate)))
            out.append(contentsOf: be16(channels))
            return out
        case let .audio(sequence, rate, channels, pcm):
            precondition(rate == 16_000 && channels == 1 && (1...maxSamples).contains(pcm.count))
            var out = be32(sequence)
            out.append(contentsOf: be32(UInt32(rate)))
            out.append(contentsOf: be16(channels))
            out.append(contentsOf: be16(pcm.count))
            for sample in pcm {
                out.append(contentsOf: be16(Int(UInt16(bitPattern: sample))))
            }
            return out
        case let .stop(session, last):
            var out = [UInt8(session & 0xFF)]
            out.append(contentsOf: be32(last))
            return out
        case let .keys(events):
            precondition((1...12).contains(events.count))
            var out = [UInt8(events.count)]
            for event in events {
                out.append(UInt8(event.kind.rawValue))
                out.append(event.down ? 1 : 0)
                out.append(contentsOf: be16(event.code))
                out.append(contentsOf: be16(event.flags))
            }
            return out
        case .ping, .pong:
            return []
        }
    }

    private static func decodePayload(_ type: StreamType, _ body: [UInt8]) -> StreamMessage? {
        var reader = Reader(body)
        switch type {
        case .hello:
            guard let role = reader.u8(), role == 1, let verdictRaw = reader.u8(),
                  let verdict = IdentityVerdict(rawValue: verdictRaw),
                  let id = reader.bytes(16), let mac = reader.bytes(6), let softwareLen = reader.u8(),
                  (1...32).contains(softwareLen), let softwareBytes = reader.bytes(softwareLen),
                  let nameLen = reader.u16(), (1...64).contains(nameLen),
                  let nameBytes = reader.bytes(nameLen), reader.finished else { return nil }
            guard let software = String(bytes: softwareBytes, encoding: .utf8),
                  let name = String(bytes: nameBytes, encoding: .utf8) else { return nil }
            return .hello(verdict: verdict, installationId: id, gatewayMac: mac, software: software, name: name)
        case .helloAck:
            guard let role = reader.u8(), role == 2, let id = reader.bytes(16), let rate = reader.u32(),
                  rate == 16_000 || rate == 44_100 || rate == 48_000,
                  let sinkRaw = reader.u8(), let sink = SinkKind(rawValue: sinkRaw), reader.finished else { return nil }
            return .helloAck(receiverId: id, playbackRate: Int(rate), sink: sink)
        case .start:
            guard let session = reader.u8(), let rate = reader.u32(), let channels = reader.u16(),
                  rate == 16_000, channels == 1, reader.finished else { return nil }
            return .start(atvvSession: session, sampleRate: Int(rate), channels: Int(channels))
        case .audio:
            guard let sequence = reader.u32(), let rate = reader.u32(), let channels = reader.u16(),
                  let count = reader.u16(), rate == 16_000, channels == 1,
                  (1...maxSamples).contains(count), let raw = reader.bytes(count * 2), reader.finished else { return nil }
            var pcm = [Int16]()
            pcm.reserveCapacity(count)
            for index in 0..<count {
                let value = (Int(raw[index * 2]) << 8) | Int(raw[index * 2 + 1])
                pcm.append(Int16(bitPattern: UInt16(value)))
            }
            return .audio(sequence: sequence, sampleRate: Int(rate), channels: Int(channels), pcm: pcm)
        case .stop:
            guard let session = reader.u8(), let last = reader.u32(), reader.finished else { return nil }
            return .stop(atvvSession: session, lastSequence: last)
        case .keys:
            guard let count = reader.u8(), (1...12).contains(count), body.count == 1 + count * 6 else { return nil }
            var events = [MappedEvent]()
            for _ in 0..<count {
                guard let kindRaw = reader.u8(), let kind = MappedKind(rawValue: kindRaw),
                      let edge = reader.u8(), edge == 0 || edge == 1,
                      let code = reader.u16(), let flags = reader.u16() else { return nil }
                events.append(MappedEvent(kind: kind, down: edge == 1, code: code, flags: flags))
            }
            return reader.finished ? .keys(events) : nil
        case .ping:
            return body.isEmpty ? .ping : nil
        case .pong:
            return body.isEmpty ? .pong : nil
        }
    }

    private static func be16(_ value: Int) -> [UInt8] {
        [UInt8((value >> 8) & 0xFF), UInt8(value & 0xFF)]
    }

    private static func be32(_ value: UInt32) -> [UInt8] {
        [UInt8((value >> 24) & 0xFF), UInt8((value >> 16) & 0xFF), UInt8((value >> 8) & 0xFF), UInt8(value & 0xFF)]
    }

    private static func read32(_ bytes: [UInt8], _ offset: Int) -> UInt32 {
        (UInt32(bytes[offset]) << 24) | (UInt32(bytes[offset + 1]) << 16) | (UInt32(bytes[offset + 2]) << 8) | UInt32(bytes[offset + 3])
    }
}

public enum DiscoveryCodec {
    public static let group = "239.255.42.31"
    public static let port = 47731
    public static let probe = 16
    public static let beacon = 17

    public struct Packet: Equatable {
        public var type: Int
        public var gatewayMac: [UInt8]
        public var tcpPort: Int
        public var id: [UInt8]
        public var name: String
        public init(type: Int, gatewayMac: [UInt8], tcpPort: Int, id: [UInt8], name: String) {
            self.type = type
            self.gatewayMac = gatewayMac
            self.tcpPort = tcpPort
            self.id = id
            self.name = name
        }
    }

    public static func encode(_ packet: Packet) -> [UInt8] {
        let name = Array(packet.name.utf8)
        precondition(packet.gatewayMac.count == 6 && packet.id.count == 16 && (1...64).contains(name.count))
        var out = StreamCodec_be32(StreamCodec.magic)
        out.append(UInt8(StreamCodec.version))
        out.append(UInt8(packet.type))
        out.append(contentsOf: packet.gatewayMac)
        out.append(contentsOf: StreamCodec_be16(packet.tcpPort))
        out.append(contentsOf: packet.id)
        out.append(UInt8(name.count))
        out.append(contentsOf: name)
        return out
    }

    public static func decode(_ bytes: [UInt8]) -> Packet? {
        if bytes.count < 31 { return nil }
        if read32(bytes, 0) != StreamCodec.magic || Int(bytes[4]) != StreamCodec.version { return nil }
        let type = Int(bytes[5])
        if type != probe && type != beacon { return nil }
        let mac = Array(bytes[6..<12])
        let port = (Int(bytes[12]) << 8) | Int(bytes[13])
        let id = Array(bytes[14..<30])
        let nameLen = Int(bytes[30])
        if !(1...64).contains(nameLen) || bytes.count != 31 + nameLen { return nil }
        guard let name = String(bytes: bytes[31..<(31 + nameLen)], encoding: .utf8) else { return nil }
        return Packet(type: type, gatewayMac: mac, tcpPort: port, id: id, name: name)
    }

    private static func read32(_ bytes: [UInt8], _ offset: Int) -> UInt32 {
        (UInt32(bytes[offset]) << 24) | (UInt32(bytes[offset + 1]) << 16) | (UInt32(bytes[offset + 2]) << 8) | UInt32(bytes[offset + 3])
    }
}

private func StreamCodec_be16(_ value: Int) -> [UInt8] {
    [UInt8((value >> 8) & 0xFF), UInt8(value & 0xFF)]
}

private func StreamCodec_be32(_ value: UInt32) -> [UInt8] {
    [UInt8((value >> 24) & 0xFF), UInt8((value >> 16) & 0xFF), UInt8((value >> 8) & 0xFF), UInt8(value & 0xFF)]
}

private struct Reader {
    let bytes: [UInt8]
    var offset = 0
    init(_ bytes: [UInt8]) { self.bytes = bytes }
    var finished: Bool { offset == bytes.count }
    mutating func u8() -> Int? { guard offset < bytes.count else { return nil }; defer { offset += 1 }; return Int(bytes[offset]) }
    mutating func u16() -> Int? {
        guard let hi = u8(), let lo = u8() else { return nil }
        return (hi << 8) | lo
    }
    mutating func u32() -> UInt32? {
        guard let a = u8(), let b = u8(), let c = u8(), let d = u8() else { return nil }
        return (UInt32(a) << 24) | (UInt32(b) << 16) | (UInt32(c) << 8) | UInt32(d)
    }
    mutating func bytes(_ count: Int) -> [UInt8]? {
        guard count >= 0, offset + count <= bytes.count else { return nil }
        let slice = Array(bytes[offset..<(offset + count)])
        offset += count
        return slice
    }
}
