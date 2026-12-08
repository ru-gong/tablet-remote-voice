// SPDX-License-Identifier: GPL-3.0-only

import Foundation

public enum LinkTransport { case wifi, ethernet, cellular, vpn, other, none }

public struct LocalLink {
    public var transport: LinkTransport
    public var ipv4: String?
    public var prefixLength: Int?
    public var gatewayMac: String?
    public init(transport: LinkTransport, ipv4: String?, prefixLength: Int?, gatewayMac: String?) {
        self.transport = transport
        self.ipv4 = ipv4
        self.prefixLength = prefixLength
        self.gatewayMac = gatewayMac
    }
}

public struct LiveBeacon {
    public var sourceIpv4: String
    public var gatewayMac: String
    public var tcpPort: Int
    public init(sourceIpv4: String, gatewayMac: String, tcpPort: Int) {
        self.sourceIpv4 = sourceIpv4
        self.gatewayMac = gatewayMac
        self.tcpPort = tcpPort
    }
}

public enum LanDecision: Equatable {
    case allow, noPeer, cellularNeedsRelay, vpnNotLan, cachedAddressRefused
    case gatewayUnknown, crossSite, notOnLink, notUnicast
}

public enum LanPolicy {
    public struct RememberedPeer {
        public var receiverId: String
        public var displayName: String
        public var siteGatewayMac: String
        public var dialAddress: String? { nil }
        public init(receiverId: String, displayName: String, siteGatewayMac: String) {
            self.receiverId = receiverId
            self.displayName = displayName
            self.siteGatewayMac = siteGatewayMac
        }
    }

    public static func decide(_ link: LocalLink, _ beacon: LiveBeacon?, fromMulticastThisSession: Bool) -> LanDecision {
        switch link.transport {
        case .cellular: return .cellularNeedsRelay
        case .vpn: return .vpnNotLan
        case .none, .other: return .noPeer
        case .wifi, .ethernet: break
        }
        guard let beacon else { return .noPeer }
        if !fromMulticastThisSession { return .cachedAddressRefused }
        guard let localGw = usableMac(link.gatewayMac), let remoteGw = usableMac(beacon.gatewayMac) else {
            return .gatewayUnknown
        }
        if localGw != remoteGw { return .crossSite }
        guard let localIp = link.ipv4.flatMap(ipv4ToUInt), let prefix = link.prefixLength,
              let remoteIp = ipv4ToUInt(beacon.sourceIpv4) else { return .notOnLink }
        if !isLanUnicast(remoteIp) { return .notUnicast }
        if !onLink(localIp, prefix, remoteIp) { return .notOnLink }
        return .allow
    }

    public static func addressesToDial(_ decision: LanDecision, _ beacon: LiveBeacon?) -> [String] {
        if decision == .allow, let beacon { return [beacon.sourceIpv4] }
        return []
    }

    public static func acceptIncoming(transport: LinkTransport, onLink: Bool, gatewaysMatch: Bool, probeSeenThisSession: Bool) -> Bool {
        (transport == .wifi || transport == .ethernet) && onLink && gatewaysMatch && probeSeenThisSession
    }

    public static func usableMac(_ raw: String?) -> String? {
        guard let normalized = normalizeMac(raw) else { return nil }
        if normalized == "00:00:00:00:00:00" || normalized == "FF:FF:FF:FF:FF:FF" { return nil }
        return normalized
    }

    public static func normalizeMac(_ raw: String?) -> String? {
        guard let raw, !raw.isEmpty else { return nil }
        let hex = raw.filter { $0.isHexDigit }
        guard hex.count == 12 else { return nil }
        return stride(from: 0, to: 12, by: 2).map { index -> String in
            let start = hex.index(hex.startIndex, offsetBy: index)
            let end = hex.index(start, offsetBy: 2)
            return String(hex[start..<end]).uppercased()
        }.joined(separator: ":")
    }

    public static func ipv4ToUInt(_ text: String) -> UInt32? {
        let parts = text.split(separator: ".")
        guard parts.count == 4 else { return nil }
        var out: UInt32 = 0
        for part in parts {
            guard let n = UInt32(part), n <= 255 else { return nil }
            out = (out << 8) | n
        }
        return out
    }

    public static func onLink(_ local: UInt32, _ prefix: Int, _ remote: UInt32) -> Bool {
        guard (1...32).contains(prefix) else { return false }
        let mask: UInt32 = prefix == 32 ? .max : (.max << (32 - prefix))
        return (local ^ remote) & mask == 0
    }

    public static func isLanUnicast(_ ip: UInt32) -> Bool {
        if ip == 0 || ip == 0xFFFF_FFFF { return false }
        let first = ip >> 24
        if first == 127 || (224...239).contains(first) { return false }
        return true
    }
}

public struct PnpIdentity: Equatable {
    public var vendorIdSource: Int
    public var vendorId: Int
    public var productId: Int
    public var productVersion: Int
    public init(vendorIdSource: Int, vendorId: Int, productId: Int, productVersion: Int) {
        self.vendorIdSource = vendorIdSource
        self.vendorId = vendorId
        self.productId = productId
        self.productVersion = productVersion
    }

    public static func parse(_ data: [UInt8]) -> PnpIdentity? {
        guard data.count == 7 else { return nil }
        func le(_ offset: Int) -> Int { Int(data[offset]) | (Int(data[offset + 1]) << 8) }
        return PnpIdentity(vendorIdSource: Int(data[0]), vendorId: le(1), productId: le(3), productVersion: le(5))
    }
}

public struct RemoteIdentity: Equatable {
    public var manufacturer: String
    public var model: String
    public var hardware: String
    public var firmware: String
    public var software: String
    public var pnp: PnpIdentity?
    public init(manufacturer: String, model: String, hardware: String, firmware: String, software: String, pnp: PnpIdentity?) {
        self.manufacturer = manufacturer
        self.model = model
        self.hardware = hardware
        self.firmware = firmware
        self.software = software
        self.pnp = pnp
    }
}

public struct IdentityDecision: Equatable {
    public var verdict: IdentityVerdict
    public var message: String
    public var mayOpenMicrophone: Bool { verdict == .accepted || verdict == .diagnosticA707 }
}

public enum Rc003Profile {
    public static let vendorId = 0x2717
    public static let productId = 0x32B8
    public static let accepted = RemoteIdentity(
        manufacturer: "MIOM", model: "RC003", hardware: "V2.0", firmware: "2671", software: "A.7.0.6",
        pnp: PnpIdentity(vendorIdSource: 1, vendorId: vendorId, productId: productId, productVersion: 0x00A4)
    )

    public static func classify(_ identity: RemoteIdentity, allowUnverifiedA707: Bool = false) -> IdentityDecision {
        if identity == accepted {
            return IdentityDecision(verdict: .accepted, message: "RC003-MS 身份通过：MIOM / RC003 / V2.0 / 2671 / A.7.0.6。")
        }
        let recorded = identity.manufacturer == accepted.manufacturer && identity.model == accepted.model
            && identity.hardware == accepted.hardware && identity.firmware == accepted.firmware
            && identity.software == "A.7.0.7" && identity.pnp == accepted.pnp
        if recorded {
            let base = "软件版本是 A.7.0.7。OpenRemoteAssistant 0.2.10 拒绝这一固件（Issue #1）。本程序不把它当作已验证可用。"
            if allowUnverifiedA707 {
                return IdentityDecision(verdict: .diagnosticA707, message: base + "诊断开关已打开，仍标明未验证。")
            }
            return IdentityDecision(verdict: .rejectedA707, message: base + "默认不开麦。")
        }
        return IdentityDecision(verdict: .unsupported, message: "型号或版本不在已验证列表中，不会开麦。")
    }
}

public enum RouteText {
    public static func gateway(from text: String) -> String? {
        field("gateway:", in: text)
    }

    public static func interfaceName(from text: String) -> String? {
        field("interface:", in: text)
    }

    private static func field(_ name: String, in text: String) -> String? {
        for line in text.split(whereSeparator: \.isNewline) {
            let parts = line.split(whereSeparator: { $0 == " " || $0 == "\t" }).map(String.init)
            if parts.count >= 2 && parts[0] == name { return parts[1] }
        }
        return nil
    }

    public static func arpMac(from text: String, ip: String) -> String? {
        for line in text.split(whereSeparator: \.isNewline) {
            let tokens = line.split(separator: " ").map(String.init)
            guard tokens.contains("(\(ip))"), let at = tokens.firstIndex(of: "at"), tokens.indices.contains(at + 1) else { continue }
            return LanPolicy.usableMac(tokens[at + 1])
        }
        return nil
    }
}
