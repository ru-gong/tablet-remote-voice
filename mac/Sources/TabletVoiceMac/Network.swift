// SPDX-License-Identifier: GPL-3.0-only

import Darwin
import Foundation
import TabletVoiceCore

enum HostLink {
    static func current() -> (LocalLink, String?) {
        let route = run("/sbin/route", ["-n", "get", "default"])
        let gatewayIP = RouteText.gateway(from: route)
        let arp = gatewayIP.map { run("/usr/sbin/arp", ["-n", $0]) } ?? ""
        let mac = gatewayIP.flatMap { RouteText.arpMac(from: arp, ip: $0) }
        let iface = RouteText.interfaceName(from: route)
        let address = ipv4(on: iface)
        let transport: LinkTransport
        if address == nil {
            transport = .none
        } else if iface?.hasPrefix("en") == true {
            transport = .wifi
        } else {
            transport = .ethernet
        }
        return (LocalLink(transport: transport, ipv4: address?.ip, prefixLength: address?.prefix, gatewayMac: mac), address?.ip)
    }

    private static func ipv4(on interfaceName: String?) -> (ip: String, prefix: Int)? {
        var pointer: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&pointer) == 0, let first = pointer else { return nil }
        defer { freeifaddrs(first) }
        var cursor: UnsafeMutablePointer<ifaddrs>? = first
        while let item = cursor {
            let name = String(cString: item.pointee.ifa_name)
            let flags = UInt32(item.pointee.ifa_flags)
            let next = item.pointee.ifa_next
            if (interfaceName == nil || name == interfaceName),
               (flags & UInt32(IFF_LOOPBACK)) == 0, (flags & UInt32(IFF_UP)) != 0,
               let address = item.pointee.ifa_addr, address.pointee.sa_family == UInt8(AF_INET),
               let ip = format(address), let prefix = prefixLength(item.pointee.ifa_netmask),
               !ip.hasPrefix("169.254.") {
                return (ip, prefix)
            }
            cursor = next
        }
        return nil
    }

    private static func format(_ address: UnsafePointer<sockaddr>) -> String? {
        var buffer = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
        var copy = address.pointee
        return withUnsafePointer(to: &copy) { pointer in
            pointer.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { ipv4 in
                var addr = ipv4.pointee.sin_addr
                guard inet_ntop(AF_INET, &addr, &buffer, socklen_t(INET_ADDRSTRLEN)) != nil else { return nil }
                return String(cString: buffer)
            }
        }
    }

    private static func prefixLength(_ mask: UnsafePointer<sockaddr>?) -> Int? {
        guard let mask, mask.pointee.sa_family == UInt8(AF_INET) else { return nil }
        var copy = mask.pointee
        let bits = withUnsafePointer(to: &copy) {
            $0.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { UInt32(bigEndian: $0.pointee.sin_addr.s_addr) }
        }
        var value = bits
        var count = 0
        while value & 0x8000_0000 != 0 && count < 32 {
            count += 1
            value <<= 1
        }
        return count
    }

    private static func run(_ path: String, _ args: [String]) -> String {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: path)
        process.arguments = args
        let pipe = Pipe()
        process.standardOutput = pipe
        process.standardError = Pipe()
        do { try process.run() } catch { return "" }
        process.waitUntilExit()
        return String(data: pipe.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
    }
}

final class LanServer {
    var onStatus: (String) -> Void = { _ in }
    var onFrame: (StreamMessage) -> Void = { _ in }
    private var running = true
    private var probes: [String: TimeInterval] = [:]
    private let lock = NSLock()
    private var joined = false

    func start() {
        let thread = Thread { [weak self] in self?.run() }
        thread.name = "lan-server"
        thread.start()
    }

    func stop() { running = false }

    private func run() {
        let udp = socket(AF_INET, SOCK_DGRAM, 0)
        let tcp = socket(AF_INET, SOCK_STREAM, 0)
        guard udp >= 0, tcp >= 0 else {
            onStatus("无法打开局域网套接字。")
            return
        }
        defer {
            close(udp)
            close(tcp)
        }
        var reuse: Int32 = 1
        setsockopt(udp, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(tcp, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
        var ttl: UInt8 = 255
        setsockopt(udp, IPPROTO_IP, IP_MULTICAST_TTL, &ttl, socklen_t(MemoryLayout<UInt8>.size))
        guard bindPort(udp, UInt16(DiscoveryCodec.port)), bindPort(tcp, 0), listen(tcp, 1) == 0 else {
            onStatus("局域网端口绑定失败。")
            return
        }
        let tcpPort = boundPort(tcp)
        let receiverId = (0..<16).map { _ in UInt8.random(in: 0...255) }
        onStatus("正在本机链路组播，TCP 端口 \(tcpPort)。中继未配置。")
        var buffer = [UInt8](repeating: 0, count: 512)
        var lastBeacon = Date.distantPast
        while running {
            let (link, localIP) = HostLink.current()
            if Date().timeIntervalSince(lastBeacon) > 1, let localIP, LanPolicy.usableMac(link.gatewayMac) != nil {
                var iface = inet_addr(localIP)
                setsockopt(udp, IPPROTO_IP, IP_MULTICAST_IF, &iface, socklen_t(MemoryLayout<in_addr_t>.size))
                if !joined {
                    var membership = ip_mreq()
                    membership.imr_multiaddr.s_addr = inet_addr(DiscoveryCodec.group)
                    membership.imr_interface.s_addr = iface
                    setsockopt(udp, IPPROTO_IP, IP_ADD_MEMBERSHIP, &membership, socklen_t(MemoryLayout<ip_mreq>.size))
                    joined = true
                }
                sendBeacon(udp, link: link, port: tcpPort, id: receiverId)
                lastBeacon = Date()
            }
            var polls = [
                pollfd(fd: udp, events: Int16(POLLIN), revents: 0),
                pollfd(fd: tcp, events: Int16(POLLIN), revents: 0),
            ]
            let ready = poll(&polls, nfds_t(polls.count), 200)
            if ready > 0 && polls[0].revents & Int16(POLLIN) != 0 {
                var sender = sockaddr_in()
                var length = socklen_t(MemoryLayout<sockaddr_in>.size)
                let count = withUnsafeMutablePointer(to: &sender) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        recvfrom(udp, &buffer, buffer.count, 0, $0, &length)
                    }
                }
                if count > 0, let packet = DiscoveryCodec.decode(Array(buffer.prefix(count))), packet.type == DiscoveryCodec.probe {
                    lock.lock()
                    probes[format(sender.sin_addr)] = Date().timeIntervalSince1970
                    lock.unlock()
                }
            }
            if ready > 0 && polls[1].revents & Int16(POLLIN) != 0 {
                var peer = sockaddr_in()
                var length = socklen_t(MemoryLayout<sockaddr_in>.size)
                let client = withUnsafeMutablePointer(to: &peer) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { accept(tcp, $0, &length) }
                }
                if client >= 0 {
                    handle(client, peer: format(peer.sin_addr), link: link, receiverId: receiverId)
                    close(client)
                }
            }
        }
    }

    private func handle(_ client: Int32, peer: String, link: LocalLink, receiverId: [UInt8]) {
        var accepted = false
        read(client) { message in
            if !accepted {
                guard case let .hello(verdict, _, mac, software, name) = message else {
                    onStatus("第一帧不是 HELLO，已断开。")
                    return false
                }
                let remoteMac = mac.map { String(format: "%02X", $0) }.joined(separator: ":")
                let match = LanPolicy.usableMac(link.gatewayMac) == LanPolicy.usableMac(remoteMac)
                let local = link.ipv4.flatMap(LanPolicy.ipv4ToUInt)
                let remote = LanPolicy.ipv4ToUInt(peer)
                let prefix = link.prefixLength
                let onLink = local != nil && remote != nil && prefix != nil && LanPolicy.onLink(local!, prefix!, remote!)
                lock.lock()
                let seen = probes[peer].map { Date().timeIntervalSince1970 - $0 < 5 } ?? false
                lock.unlock()
                guard LanPolicy.acceptIncoming(transport: link.transport, onLink: onLink, gatewaysMatch: match, probeSeenThisSession: seen) else {
                    onStatus("拒绝 \(peer)：不是当前二层链路，或没有刚收到的组播探测。")
                    return false
                }
                accepted = true
                let storedRate = UserDefaults.standard.integer(forKey: "playbackRate")
                let sink: SinkKind = UserDefaults.standard.string(forKey: "sink") == "blackhole" ? .blackHole2ch : .openRemoteAudio
                let ack = StreamMessage.helloAck(
                    receiverId: receiverId,
                    playbackRate: PlaybackRate.supported(storedRate) ? storedRate : 48_000,
                    sink: sink
                )
                let bytes = StreamCodec.encode(ack)
                _ = bytes.withUnsafeBytes { send(client, $0.baseAddress, bytes.count, 0) }
                onStatus("平板「\(name)」已连接，遥控器软件 \(software)。")
                if verdict == .diagnosticA707 || verdict == .rejectedA707 {
                    onStatus("这只遥控器是 A.7.0.7，未验证。OpenRemoteAssistant 0.2.10 会拒绝它。")
                }
            }
            onFrame(message)
            return true
        }
    }

    private func read(_ client: Int32, _ body: (StreamMessage) -> Bool) {
        var stream = [UInt8]()
        var scratch = [UInt8](repeating: 0, count: 8192)
        while running {
            let count = recv(client, &scratch, scratch.count, 0)
            if count <= 0 { return }
            stream.append(contentsOf: scratch.prefix(count))
            var blocked = false
            while !blocked {
                switch StreamCodec.decodeOne(stream) {
                case .incomplete:
                    blocked = true
                case let .invalid(reason):
                    onStatus("平板数据帧无效（\(reason)）。")
                    return
                case let .one(message, consumed):
                    stream.removeFirst(consumed)
                    if !body(message) { return }
                }
            }
        }
    }

    private func sendBeacon(_ fd: Int32, link: LocalLink, port: Int, id: [UInt8]) {
        let mac = macBytes(link.gatewayMac)
        let packet = DiscoveryCodec.encode(
            DiscoveryCodec.Packet(type: DiscoveryCodec.beacon, gatewayMac: mac, tcpPort: port, id: id, name: ProcessInfo.processInfo.hostName)
        )
        var destination = sockaddr_in()
        destination.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        destination.sin_family = sa_family_t(AF_INET)
        destination.sin_port = in_port_t(DiscoveryCodec.port).bigEndian
        destination.sin_addr.s_addr = inet_addr(DiscoveryCodec.group)
        _ = packet.withUnsafeBytes { raw in
            withUnsafePointer(to: &destination) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    sendto(fd, raw.baseAddress, packet.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
        }
    }

    private func bindPort(_ fd: Int32, _ port: UInt16) -> Bool {
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = port.bigEndian
        address.sin_addr.s_addr = inet_addr("0.0.0.0")
        return withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) == 0
            }
        }
    }

    private func boundPort(_ fd: Int32) -> Int {
        var address = sockaddr_in()
        var length = socklen_t(MemoryLayout<sockaddr_in>.size)
        let result = withUnsafeMutablePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &length) }
        }
        guard result == 0 else { return 0 }
        return Int(UInt16(bigEndian: address.sin_port))
    }

    private func format(_ address: in_addr) -> String {
        var address = address
        var buffer = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
        guard inet_ntop(AF_INET, &address, &buffer, socklen_t(INET_ADDRSTRLEN)) != nil else { return "" }
        return String(cString: buffer)
    }

    private func macBytes(_ text: String?) -> [UInt8] {
        guard let normalized = LanPolicy.usableMac(text) else { return [UInt8](repeating: 0, count: 6) }
        return normalized.split(separator: ":").compactMap { UInt8($0, radix: 16) }
    }
}
