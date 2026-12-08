// SPDX-License-Identifier: GPL-3.0-only

import AppKit
import Foundation
import TabletVoiceCore

final class AppDelegate: NSObject, NSApplicationDelegate {
    private var window: NSWindow?
    private let status = NSTextField(wrappingLabelWithString: "正在启动。")
    private let sinkLabel = NSTextField(wrappingLabelWithString: "虚拟麦克风：还没有检测。")
    private let warning = NSTextField(wrappingLabelWithString: "不会修改系统默认输入或输出。")
    private let cueField = NSTextField(string: "450")
    private let tailField = NSTextField(string: "250")
    private let relayHost = NSTextField(string: "")
    private let relayPort = NSTextField(string: "47631")
    private let relayToken = NSSecureTextField(string: "")
    private let relayPin = NSTextField(string: "")
    private let player = VirtualMicPlayer()
    private let server = LanServer()
    private let relayLink = RelayLink()
    private var session: TypelessPressSession?
    private var outputRate = 48_000
    private var sinkReady = false
    private var inputUID: String?
    private var timer: Timer?

    func applicationDidFinishLaunching(_ notification: Notification) {
        cueField.stringValue = String(UserDefaults.standard.integer(forKey: "cueMillis").nonZero ?? 450)
        tailField.stringValue = String(UserDefaults.standard.integer(forKey: "tailMillis").nonZero ?? 250)
        relayHost.stringValue = UserDefaults.standard.string(forKey: "relayHost") ?? ""
        relayPort.stringValue = String(UserDefaults.standard.integer(forKey: "relayPort").nonZero ?? RelayCodec.defaultPort)
        relayToken.stringValue = UserDefaults.standard.string(forKey: "relayToken") ?? ""
        relayPin.stringValue = UserDefaults.standard.string(forKey: "relayPin") ?? ""
        buildWindow()
        refreshDevices()
        relayLink.onStatus = { [weak self] text in
            DispatchQueue.main.async { self?.append(text) }
        }
        relayLink.onVoice = { [weak self] message in
            DispatchQueue.main.async { self?.handle(message, fromRelay: true) }
        }
        saveRelay(announce: false)
        server.onStatus = { [weak self] text in
            DispatchQueue.main.async { self?.append(text) }
        }
        server.onFrame = { [weak self] message in
            DispatchQueue.main.async { self?.handle(message, fromRelay: false) }
        }
        server.start()
        timer = Timer.scheduledTimer(withTimeInterval: 0.02, repeats: true) { [weak self] _ in
            self?.tick()
        }
        append("接收端已启动。请先给本程序辅助功能权限，并在 Typeless 里把麦克风锁定到下面写的虚拟设备。")
    }

    func applicationWillTerminate(_ notification: Notification) {
        timer?.invalidate()
        KeyInjector.forceReleaseRightOption()
        server.stop()
        relayLink.stop()
        player.stop()
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }

    private func buildWindow() {
        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 560, height: 760),
            styleMask: [.titled, .closable, .miniaturizable],
            backing: .buffered,
            defer: false
        )
        window.title = "平板遥控语音接收端"
        guard let content = window.contentView else { return }
        let title = NSTextField(labelWithString: "平板遥控语音接收端")
        title.font = .boldSystemFont(ofSize: 20)
        title.frame = NSRect(x: 24, y: 710, width: 512, height: 28)
        let intro = NSTextField(wrappingLabelWithString: "接收平板音频，写进虚拟麦克风，并发送右 Option（与 Typeless 听写快捷键一致）。同一地点可走局域网；离开后走深圳中继。不合成 Fn/F19，也不把虚拟设备设成系统默认。本机或经 UU 按下右 Option 也可能触发听写。")
        intro.frame = NSRect(x: 24, y: 650, width: 512, height: 52)
        sinkLabel.frame = NSRect(x: 24, y: 600, width: 512, height: 44)
        warning.frame = NSRect(x: 24, y: 564, width: 512, height: 32)
        warning.textColor = .secondaryLabelColor
        let hostLabel = NSTextField(labelWithString: "中继主机")
        hostLabel.frame = NSRect(x: 24, y: 528, width: 70, height: 22)
        relayHost.placeholderString = "例如 47.107.156.105"
        relayHost.frame = NSRect(x: 96, y: 526, width: 200, height: 24)
        let portLabel = NSTextField(labelWithString: "端口")
        portLabel.frame = NSRect(x: 306, y: 528, width: 36, height: 22)
        relayPort.frame = NSRect(x: 344, y: 526, width: 70, height: 24)
        let tokenLabel = NSTextField(labelWithString: "令牌")
        tokenLabel.frame = NSRect(x: 24, y: 496, width: 70, height: 22)
        relayToken.frame = NSRect(x: 96, y: 494, width: 180, height: 24)
        let pinLabel = NSTextField(labelWithString: "指纹")
        pinLabel.frame = NSRect(x: 286, y: 496, width: 36, height: 22)
        relayPin.frame = NSRect(x: 324, y: 494, width: 210, height: 24)
        let relayButton = NSButton(title: "连接中继", target: self, action: #selector(saveRelayAction))
        relayButton.frame = NSRect(x: 420, y: 526, width: 116, height: 28)
        status.frame = NSRect(x: 24, y: 176, width: 512, height: 300)
        status.font = .monospacedSystemFont(ofSize: 12, weight: .regular)
        let cueLabel = NSTextField(labelWithString: "提示音等待（毫秒）")
        cueLabel.frame = NSRect(x: 24, y: 140, width: 160, height: 22)
        cueField.frame = NSRect(x: 190, y: 138, width: 80, height: 24)
        let tailLabel = NSTextField(labelWithString: "尾部静音（毫秒）")
        tailLabel.frame = NSRect(x: 290, y: 140, width: 140, height: 22)
        tailField.frame = NSRect(x: 430, y: 138, width: 80, height: 24)
        let access = NSButton(title: "请求辅助功能", target: self, action: #selector(promptAccess))
        access.frame = NSRect(x: 24, y: 80, width: 160, height: 32)
        let refresh = NSButton(title: "重新检测虚拟麦克风", target: self, action: #selector(refreshDevices))
        refresh.frame = NSRect(x: 196, y: 80, width: 180, height: 32)
        for view in [title, intro, sinkLabel, warning, hostLabel, relayHost, portLabel, relayPort, tokenLabel, relayToken, pinLabel, relayPin, relayButton, status, cueLabel, cueField, tailLabel, tailField, access, refresh] {
            content.addSubview(view)
        }
        window.center()
        window.makeKeyAndOrderFront(nil)
        self.window = window
    }

    @objc private func saveRelayAction() {
        saveRelay(announce: true)
    }

    private func saveRelay(announce: Bool) {
        let port = Int(relayPort.stringValue.trimmingCharacters(in: .whitespaces)) ?? RelayCodec.defaultPort
        let settings = RelaySettings(
            host: relayHost.stringValue.trimmingCharacters(in: .whitespaces),
            port: port,
            token: relayToken.stringValue.trimmingCharacters(in: .whitespaces),
            certSha256: relayPin.stringValue.trimmingCharacters(in: .whitespaces)
        )
        UserDefaults.standard.set(settings.host, forKey: "relayHost")
        UserDefaults.standard.set(settings.port, forKey: "relayPort")
        UserDefaults.standard.set(settings.token, forKey: "relayToken")
        UserDefaults.standard.set(settings.certSha256, forKey: "relayPin")
        if announce { append(settings.describe()) }
        relayLink.start(settings)
    }

    @objc private func promptAccess() {
        let trusted = KeyInjector.trusted(prompt: true)
        append(trusted ? "辅助功能已经允许。" : "请在系统设置的辅助功能里允许「平板遥控语音接收端」。")
    }

    @objc private func refreshDevices() {
        let devices = CoreAudioCatalog.devices()
        let choice = VirtualMic.select(devices.map(\.endpoint))
        let hal: HalDevice?
        let input: String?
        switch choice {
        case let .openRemoteAudio(outputUid, inputUid, inputName):
            hal = devices.first { $0.endpoint.uid == outputUid }
            input = inputUid
            sinkLabel.stringValue = "播放到「\(VirtualMic.openRemoteOutputName)」。Typeless 请选择「\(inputName)」。"
            UserDefaults.standard.set("openremote", forKey: "sink")
        case let .blackHole2ch(outputUid, name):
            hal = devices.first { $0.endpoint.uid == outputUid }
            input = outputUid
            sinkLabel.stringValue = "没有找到 OpenRemoteAudio。播放到「\(name)」。Typeless 请选择同名设备。"
            UserDefaults.standard.set("blackhole", forKey: "sink")
        case .missing:
            hal = nil
            input = nil
            sinkReady = false
            player.stop()
            sinkLabel.stringValue = "没有找到「遥控器麦克风」或 BlackHole 2ch。请先安装其中之一，不要把它设成系统默认设备。"
            return
        }
        inputUID = input
        guard let hal else {
            sinkReady = false
            sinkLabel.stringValue = "设备列表里没有可写的输出端。"
            return
        }
        if let error = player.start(device: hal) {
            sinkReady = false
            append(error)
            return
        }
        outputRate = hal.sampleRate
        UserDefaults.standard.set(hal.sampleRate, forKey: "playbackRate")
        sinkReady = true
        session = makeSession()
        var notes = "采样率 \(hal.sampleRate) Hz。"
        if CoreAudioCatalog.defaultInputUID() == input || CoreAudioCatalog.defaultOutputUID() == hal.endpoint.uid {
            notes += " 系统默认设备目前指向这个虚拟设备。本程序没有改它；请在系统设置里改回原来的麦克风和扬声器，并只在 Typeless 里锁定该虚拟麦克风。"
        }
        append(notes)
    }

    private func handle(_ message: StreamMessage, fromRelay: Bool) {
        switch message {
        case let .hello(verdict, _, _, software, _):
            if fromRelay { sendRelayAck() }
            if verdict == .diagnosticA707 || verdict == .rejectedA707 {
                append("平板报告固件 \(software)，未验证。")
            }
        case .start:
            guard sinkReady else {
                append("收到开始，但虚拟麦克风没准备好，没有发送快捷键。")
                return
            }
            guard KeyInjector.trusted(prompt: false) else {
                append("收到开始，但没有辅助功能权限，没有发送快捷键。")
                return
            }
            KeyInjector.forceReleaseRightOption()
            session = makeSession()
            perform(session?.remoteStart() ?? [])
        case let .audio(_, _, _, pcm):
            perform(session?.audio(pcm) ?? [])
        case .stop:
            perform(session?.remoteStop() ?? [])
        case let .keys(events):
            let returns = events.filter { $0.kind == .keyboard && $0.code == ConfirmEnterMac.returnKey }
            if returns.isEmpty { break }
            guard KeyInjector.trusted(prompt: false) else {
                append("收到确认键，但没有辅助功能权限，没有发出回车。")
                return
            }
            for event in returns {
                if !KeyInjector.postReturn(down: event.down) {
                    append("回车没有发出。请确认辅助功能权限。")
                    return
                }
            }
            append(returns.contains { $0.down } ? "已发出回车。" : "已松开回车。")
        default:
            break
        }
    }

    private func sendRelayAck() {
        let rate = UserDefaults.standard.integer(forKey: "playbackRate")
        let sink: SinkKind = UserDefaults.standard.string(forKey: "sink") == "blackhole" ? .blackHole2ch : .openRemoteAudio
        relayLink.sendVoice(.helloAck(
            receiverId: [UInt8](repeating: 2, count: 16),
            playbackRate: PlaybackRate.supported(rate) ? rate : 48_000,
            sink: sink
        ))
    }

    private func tick() {
        perform(session?.pushTime(20) ?? [])
    }

    private func perform(_ effects: [SessionEffect]) {
        for effect in effects {
            switch effect {
            case let .keys(keys):
                if !KeyInjector.post(keys) {
                    KeyInjector.forceReleaseRightOption()
                    append("快捷键没有发出。请确认辅助功能权限。已尝试松开右 Option。")
                }
            case let .pcm(samples):
                player.enqueue(samples)
            }
        }
    }

    private func makeSession() -> TypelessPressSession {
        var timing = TypelessTiming()
        timing.cueWaitMillis = bounded(cueField.stringValue, fallback: 450)
        timing.silenceTailMillis = bounded(tailField.stringValue, fallback: 250)
        UserDefaults.standard.set(timing.cueWaitMillis, forKey: "cueMillis")
        UserDefaults.standard.set(timing.silenceTailMillis, forKey: "tailMillis")
        return TypelessPressSession(
            timing: timing,
            outputRate: outputRate,
            converter: StreamingResampler(from: 16_000, to: outputRate)
        )
    }

    private func bounded(_ text: String, fallback: Int) -> Int {
        let value = Int(text.trimmingCharacters(in: .whitespaces)) ?? fallback
        return min(2_000, max(50, value))
    }

    private func append(_ line: String) {
        let existing = status.stringValue
        let lines = (line + "\n" + existing).split(separator: "\n", omittingEmptySubsequences: false).prefix(16)
        status.stringValue = lines.joined(separator: "\n")
    }
}

private extension Int {
    var nonZero: Int? { self == 0 ? nil : self }
}

@main
enum TabletVoiceReceiverMain {
    static func main() {
        let application = NSApplication.shared
        let delegate = AppDelegate()
        application.delegate = delegate
        application.setActivationPolicy(.regular)
        application.run()
    }
}
