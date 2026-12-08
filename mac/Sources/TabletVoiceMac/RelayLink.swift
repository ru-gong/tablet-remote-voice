// SPDX-License-Identifier: GPL-3.0-only

import CryptoKit
import Foundation
import Network
import Security
import TabletVoiceCore

final class RelayLink {
    var onStatus: (String) -> Void = { _ in }
    var onVoice: (StreamMessage) -> Void = { _ in }
    private let queue = DispatchQueue(label: "tablet-relay-link")
    private var connection: NWConnection?
    private var buffer: [UInt8] = []
    private var running = false
    private var settings = RelaySettings()
    private var generation = 0
    private var reconnectPending = false
    private var sendsInFlight = 0
    private var oldestSend: Date?

    func start(_ settings: RelaySettings) {
        queue.async {
            self.settings = settings
            self.running = settings.configured
            if !settings.configured {
                self.cancelCurrent()
                self.onStatus(settings.describe())
                return
            }
            self.connect()
        }
    }

    func stop() {
        queue.async {
            self.running = false
            self.reconnectPending = false
            self.cancelCurrent()
        }
    }

    func sendVoice(_ message: StreamMessage) {
        let bytes = RelayCodec.encode(.data(packet: StreamCodec.encode(message)))
        queue.async { self.send(bytes, generation: self.generation) }
    }

    private func connect() {
        guard running else { return }
        reconnectPending = false
        generation += 1
        let current = generation
        cancelCurrent()
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 15
        tcp.keepaliveInterval = 5
        tcp.keepaliveCount = 3
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_peer_authentication_required(tls.securityProtocolOptions, true)
        if !settings.certSha256.isEmpty {
            let pin = settings.certSha256
            sec_protocol_options_set_verify_block(tls.securityProtocolOptions, { _, trust, complete in
                complete(Self.matches(trust, pin))
            }, queue)
        }
        let parameters = NWParameters(tls: tls, tcp: tcp)
        let port = NWEndpoint.Port(rawValue: UInt16(settings.port)) ?? 47631
        let connection = NWConnection(host: NWEndpoint.Host(settings.host), port: port, using: parameters)
        self.connection = connection
        connection.stateUpdateHandler = { [weak self] state in
            guard let self, current == self.generation else { return }
            switch state {
            case .ready:
                self.buffer.removeAll()
                self.onStatus("已连上中继 \(self.settings.host):\(self.settings.port)。")
                self.send(RelayCodec.encode(.auth(role: .mac, token: self.settings.token)), generation: current)
                self.receive(current)
                self.watchSend(current)
                self.scheduleProbe(current)
            case let .failed(error):
                self.onStatus("中继连接失败：\(error.localizedDescription)。不会改用记住的局域网地址。")
                self.scheduleReconnect(current)
            default:
                break
            }
        }
        connection.start(queue: queue)
    }

    /// One reconnect per dead connection. A callback from the connection we just
    /// replaced must not cancel the new one; that loop was closing a live TLS
    /// session every couple of seconds and leaking pipes.
    private func scheduleReconnect(_ generation: Int) {
        guard running, generation == self.generation, !reconnectPending else { return }
        reconnectPending = true
        queue.asyncAfter(deadline: .now() + 2) { [weak self] in
            guard let self, self.running, generation == self.generation else { return }
            self.connect()
        }
    }

    private func cancelCurrent() {
        let old = connection
        connection = nil
        old?.stateUpdateHandler = nil
        old?.cancel()
    }

    private func receive(_ generation: Int) {
        connection?.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] data, _, complete, error in
            guard let self, self.running, generation == self.generation else { return }
            if let data {
                self.buffer.append(contentsOf: data)
                self.drain()
            }
            if complete || error != nil {
                self.scheduleReconnect(generation)
                return
            }
            self.receive(generation)
        }
    }

    private func drain() {
        while true {
            switch RelayCodec.decodeOne(buffer) {
            case .incomplete:
                return
            case let .invalid(reason):
                onStatus("中继帧无效（\(reason)）。")
                running = false
                cancelCurrent()
                return
            case let .one(message, consumed):
                buffer.removeFirst(consumed)
                switch message {
                case let .authFail(reason):
                    onStatus("中继拒绝了令牌：\(reason)")
                    running = false
                    cancelCurrent()
                    return
                case .authOk:
                    onStatus("中继已接受这台 Mac。")
                case let .data(packet):
                    if case let .one(voice, _) = StreamCodec.decodeOne(packet) {
                        onVoice(voice)
                    }
                default:
                    break
                }
            }
        }
    }

    private func send(_ bytes: [UInt8], generation: Int) {
        guard let connection, generation == self.generation else { return }
        if sendsInFlight == 0 { oldestSend = Date() }
        sendsInFlight += 1
        connection.send(content: Data(bytes), completion: .contentProcessed { [weak self] error in
            self?.queue.async {
                guard let self, generation == self.generation else { return }
                self.sendsInFlight = max(0, self.sendsInFlight - 1)
                if self.sendsInFlight == 0 { self.oldestSend = nil }
                if error != nil {
                    self.onStatus("中继没有响应，正在重连。")
                    self.scheduleReconnect(generation)
                }
            }
        })
    }

    private func watchSend(_ generation: Int) {
        queue.asyncAfter(deadline: .now() + 2) { [weak self] in
            guard let self, self.running, generation == self.generation else { return }
            if let started = self.oldestSend, Date().timeIntervalSince(started) > 12 {
                self.onStatus("中继没有响应，正在重连。")
                self.scheduleReconnect(generation)
                return
            }
            self.watchSend(generation)
        }
    }

    private func scheduleProbe(_ generation: Int) {
        queue.asyncAfter(deadline: .now() + 10) { [weak self] in
            guard let self, self.running, generation == self.generation else { return }
            if self.sendsInFlight == 0 {
                let probe = RelayCodec.encode(.data(packet: StreamCodec.encode(.ping)))
                self.send(probe, generation: generation)
            }
            self.scheduleProbe(generation)
        }
    }

    private static func matches(_ trust: sec_trust_t, _ pin: String) -> Bool {
        let secTrust = sec_trust_copy_ref(trust).takeRetainedValue()
        guard let chain = SecTrustCopyCertificateChain(secTrust) as? [SecCertificate], let leaf = chain.first else {
            return false
        }
        let digest = SHA256.hash(data: SecCertificateCopyData(leaf) as Data)
        let actual = digest.map { String(format: "%02x", $0) }.joined()
        let expected = pin.lowercased().filter { $0.isHexDigit }
        return actual == expected
    }
}
