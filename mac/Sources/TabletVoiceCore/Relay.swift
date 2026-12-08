// SPDX-License-Identifier: GPL-3.0-only

import Foundation

public enum RelayRole: Int {
    case tablet = 1
    case mac = 2
}

public struct RelaySettings: Equatable {
    public var host: String
    public var port: Int
    public var token: String
    public var certSha256: String
    public init(host: String = "", port: Int = RelayCodec.defaultPort, token: String = "", certSha256: String = "") {
        self.host = host
        self.port = port
        self.token = token
        self.certSha256 = certSha256
    }

    public var configured: Bool {
        !host.trimmingCharacters(in: .whitespaces).isEmpty && !token.isEmpty && (1...65535).contains(port)
    }

    public func describe() -> String {
        if !configured {
            return "中继未配置。离开当前局域网后无法把语音送到 Mac。示例地址 \(RelayCodec.exampleHost):\(RelayCodec.defaultPort)，令牌不要写进仓库。"
        }
        return "中继 \(host):\(port) 已填写。蜂窝和 VPN 走这条出站连接。"
    }
}

public enum RelayPolicy {
    public static let persistsToDisk = false
    public static func audioSink() -> String? { nil }
}

public enum AudioPath { case lan, relay, none }

public enum PathChoice {
    public static func choose(lanConnected: Bool, relayConnected: Bool, transport: LinkTransport) -> AudioPath {
        if transport == .cellular || transport == .vpn {
            return relayConnected ? .relay : .none
        }
        if lanConnected && (transport == .wifi || transport == .ethernet) { return .lan }
        if relayConnected { return .relay }
        return .none
    }
}

public enum RelayMessage: Equatable {
    case auth(role: RelayRole, token: String)
    case authOk(role: RelayRole)
    case authFail(reason: String)
    case data(packet: [UInt8])
}

public enum RelayDecode {
    case incomplete
    case invalid(String)
    case one(RelayMessage, Int)
}

public enum RelayCodec {
    public static let magic: UInt32 = 0x524C5931
    public static let version = 1
    public static let defaultPort = 47631
    public static let exampleHost = "47.107.156.105"
    public static let maxPayload = 20 * 1024

    public static func encode(_ message: RelayMessage) -> [UInt8] {
        let body = payload(message)
        var out = be32(magic)
        out.append(UInt8(version))
        out.append(UInt8(typeCode(message)))
        out.append(contentsOf: [0, 0])
        out.append(contentsOf: be32(UInt32(body.count)))
        out.append(contentsOf: body)
        return out
    }

    public static func decodeOne(_ buffer: [UInt8]) -> RelayDecode {
        if buffer.count < 12 { return .incomplete }
        let magicValue = read32(buffer, 0)
        if magicValue != magic { return .invalid("magic") }
        let versionValue = Int(buffer[4])
        let type = Int(buffer[5])
        let length = Int(read32(buffer, 8))
        if versionValue != version { return .invalid("version") }
        if length < 0 || length > maxPayload { return .invalid("length") }
        if buffer.count < 12 + length { return .incomplete }
        let body = Array(buffer[12..<(12 + length)])
        guard let message = decodePayload(type, body) else { return .invalid("payload") }
        return .one(message, 12 + length)
    }

    public static func tokenMatches(_ expected: String, _ presented: String) -> Bool {
        let a = Array(expected.utf8)
        let b = Array(presented.utf8)
        if a.isEmpty || b.isEmpty || a.count != b.count { return false }
        return constantEqual(a, b)
    }

    private static func constantEqual(_ a: [UInt8], _ b: [UInt8]) -> Bool {
        var diff: UInt8 = 0
        for index in a.indices { diff |= a[index] ^ b[index] }
        return diff == 0
    }

    private static func typeCode(_ message: RelayMessage) -> Int {
        switch message {
        case .auth: return 1
        case .authOk: return 2
        case .authFail: return 3
        case .data: return 4
        }
    }

    private static func payload(_ message: RelayMessage) -> [UInt8] {
        switch message {
        case let .auth(role, token):
            return [UInt8(role.rawValue)] + Array(token.utf8)
        case let .authOk(role):
            return [UInt8(role.rawValue)]
        case let .authFail(reason):
            return Array(reason.utf8)
        case let .data(packet):
            return packet
        }
    }

    private static func decodePayload(_ type: Int, _ body: [UInt8]) -> RelayMessage? {
        switch type {
        case 1:
            guard body.count >= 2, let role = RelayRole(rawValue: Int(body[0])),
                  let token = String(bytes: body.dropFirst(), encoding: .utf8) else { return nil }
            return .auth(role: role, token: token)
        case 2:
            guard body.count == 1, let role = RelayRole(rawValue: Int(body[0])) else { return nil }
            return .authOk(role: role)
        case 3:
            guard (1...80).contains(body.count), let reason = String(bytes: body, encoding: .utf8) else { return nil }
            return .authFail(reason: reason)
        case 4:
            guard body.count >= 12, body.starts(with: [0x52, 0x43, 0x56, 0x31]) else { return nil }
            return .data(packet: body)
        default:
            return nil
        }
    }

    private static func be32(_ value: UInt32) -> [UInt8] {
        [UInt8((value >> 24) & 0xFF), UInt8((value >> 16) & 0xFF), UInt8((value >> 8) & 0xFF), UInt8(value & 0xFF)]
    }

    private static func read32(_ bytes: [UInt8], _ offset: Int) -> UInt32 {
        (UInt32(bytes[offset]) << 24) | (UInt32(bytes[offset + 1]) << 16) | (UInt32(bytes[offset + 2]) << 8) | UInt32(bytes[offset + 3])
    }
}
