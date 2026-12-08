// SPDX-License-Identifier: GPL-3.0-only
// Right Option (kVK_RightOption / 0x3D) press-to-start / press-to-stop.
// Matches Typeless dictationMode "RightOption". Control/Shift/F19/Fn/Left
// Option are never synthesized. Pre-roll waits out the Typeless cue, then a
// short silence tail is played before the stop tap.

import Foundation

public enum MacKey: Int {
    /// kVK_RightOption
    case rightOption = 0x3D
}

public struct SyntheticKey: Equatable {
    public var code: MacKey
    public var down: Bool
    public var control: Bool
    public var option: Bool
    public var shift: Bool
    public var function: Bool
    /// When true, CGEvent flags include NX_DEVICERALTKEYMASK (right Option).
    public var rightAlternate: Bool
    public init(
        code: MacKey,
        down: Bool,
        control: Bool = false,
        option: Bool = false,
        shift: Bool = false,
        function: Bool = false,
        rightAlternate: Bool = false
    ) {
        self.code = code
        self.down = down
        self.control = control
        self.option = option
        self.shift = shift
        self.function = function
        self.rightAlternate = rightAlternate
    }
}

public enum ConfirmEnterMac {
    public static let returnKey = 36
}

public enum TypelessChord {
    public static func press() -> [SyntheticKey] {
        [
            SyntheticKey(
                code: .rightOption,
                down: true,
                control: false,
                option: true,
                shift: false,
                function: false,
                rightAlternate: true
            )
        ]
    }

    public static func release() -> [SyntheticKey] {
        [
            SyntheticKey(
                code: .rightOption,
                down: false,
                control: false,
                option: false,
                shift: false,
                function: false,
                rightAlternate: false
            )
        ]
    }
}

public struct TypelessTiming {
    public var tapMillis: Int = 80
    public var cueWaitMillis: Int = 450
    public var silenceTailMillis: Int = 250
    public var outputCushionMillis: Int = 80
    public var maxPreRollSamples: Int = 80_000
    public init() {}
}

public protocol SampleRateConverter: AnyObject {
    func process(_ input: [Int16]) -> [Int16]
    func flush() -> [Int16]
    func reset()
}

public final class StreamingResampler: SampleRateConverter {
    private let from: Int
    private let to: Int
    private var inputCount: Int64 = 0
    private var produced: Int64 = 0
    private var firstIndex: Int64 = 0
    private var samples: [Int] = []

    public init(from: Int, to: Int) {
        self.from = from
        self.to = to
    }

    public func process(_ input: [Int16]) -> [Int16] {
        if input.isEmpty { return [] }
        if from == to {
            inputCount += Int64(input.count)
            produced += Int64(input.count)
            return input
        }
        for sample in input {
            samples.append(Int(sample))
            inputCount += 1
        }
        return pull(flushing: false)
    }

    public func flush() -> [Int16] {
        if from == to || inputCount == 0 { return [] }
        return pull(flushing: true)
    }

    public func reset() {
        inputCount = 0
        produced = 0
        firstIndex = 0
        samples.removeAll()
    }

    private func pull(flushing: Bool) -> [Int16] {
        let target = flushing ? inputCount * Int64(to) / Int64(from) : Int64.max
        var out: [Int16] = []
        while produced < target {
            let srcNum = produced * Int64(from)
            let i = srcNum / Int64(to)
            let frac = srcNum % Int64(to)
            if !flushing && i + 1 >= inputCount && frac != 0 { break }
            if !flushing && i >= inputCount { break }
            if flushing && i >= inputCount { break }
            let a = sampleAt(min(i, inputCount - 1))
            let b = sampleAt(min(i + 1, inputCount - 1))
            let value = a + (b - a) * frac / Int64(to)
            out.append(Int16(clamping: value))
            produced += 1
            while samples.count > 2 && firstIndex + 1 < i {
                samples.removeFirst()
                firstIndex += 1
            }
        }
        return out
    }

    private func sampleAt(_ absolute: Int64) -> Int64 {
        let index = Int(absolute - firstIndex)
        precondition(samples.indices.contains(index))
        return Int64(samples[index])
    }
}

public enum SessionEffect: Equatable {
    case keys([SyntheticKey])
    case pcm([Int16])
}

public enum TypelessPhase: Equatable { case idle, tappingStart, waitingCue, playing, tailing, tappingStop }

public final class TypelessPressSession {
    public private(set) var phase: TypelessPhase = .idle
    private let timing: TypelessTiming
    private let outputRate: Int
    private let converter: SampleRateConverter
    private var now = 0
    private var generation = 0
    private var preRoll: [Int16] = []
    private var remoteEnded = false
    private var pendingSamples: [Int16] = []
    private var pendingEnded = false
    private var hasPending = false
    private var alarms: [Alarm] = []

    private struct Alarm {
        var due: Int
        var generation: Int
        var fire: (Int) -> [SessionEffect]
    }

    public init(timing: TypelessTiming = TypelessTiming(), outputRate: Int = 48_000, converter: SampleRateConverter? = nil) {
        self.timing = timing
        self.outputRate = outputRate
        self.converter = converter ?? StreamingResampler(from: 16_000, to: outputRate)
    }

    public func remoteStart() -> [SessionEffect] {
        switch phase {
        case .idle:
            return beginSession([], alreadyEnded: false)
        case .tailing, .tappingStop:
            if !hasPending {
                hasPending = true
                pendingSamples = []
                pendingEnded = false
            }
            return []
        default:
            return []
        }
    }

    public func remoteStop() -> [SessionEffect] {
        switch phase {
        case .idle:
            return []
        case .tappingStart, .waitingCue:
            remoteEnded = true
            return []
        case .playing:
            return beginTail(from: now)
        case .tailing, .tappingStop:
            remoteEnded = true
            return []
        }
    }

    public func audio(_ samples: [Int16]) -> [SessionEffect] {
        if samples.isEmpty { return [] }
        if hasPending && phase != .idle {
            pendingSamples = appendCap(pendingSamples, samples)
            return []
        }
        switch phase {
        case .tappingStart, .waitingCue:
            preRoll = appendCap(preRoll, samples)
            return []
        case .playing:
            return emit(converter.process(samples))
        default:
            return []
        }
    }

    public func pushTime(_ deltaMs: Int) -> [SessionEffect] {
        precondition(deltaMs >= 0)
        now += deltaMs
        return drain()
    }

    private func beginSession(_ preloaded: [Int16], alreadyEnded: Bool) -> [SessionEffect] {
        generation += 1
        let gen = generation
        converter.reset()
        phase = .tappingStart
        preRoll = preloaded
        remoteEnded = alreadyEnded
        schedule(timing.tapMillis, gen, now) { due in self.releaseStart(gen, due) }
        return [.keys(TypelessChord.press())]
    }

    private func releaseStart(_ gen: Int, _ due: Int) -> [SessionEffect] {
        guard phase == .tappingStart, generation == gen else { return [] }
        phase = .waitingCue
        schedule(timing.cueWaitMillis, gen, due) { playDue in self.enterPlaying(gen, playDue) }
        return [.keys(TypelessChord.release())]
    }

    private func enterPlaying(_ gen: Int, _ due: Int) -> [SessionEffect] {
        guard phase == .waitingCue, generation == gen else { return [] }
        phase = .playing
        let buffered = preRoll
        preRoll = []
        var effects = emit(converter.process(buffered))
        if remoteEnded { effects.append(contentsOf: beginTail(from: due)) }
        return effects
    }

    private func beginTail(from: Int) -> [SessionEffect] {
        phase = .tailing
        let gen = generation
        let flushed = converter.flush()
        let silenceCount = timing.silenceTailMillis * outputRate / 1000
        let silence = [Int16](repeating: 0, count: silenceCount)
        schedule(timing.silenceTailMillis + timing.outputCushionMillis, gen, from) { due in
            self.beginStopTap(gen, due)
        }
        return emit(flushed + silence)
    }

    private func beginStopTap(_ gen: Int, _ due: Int) -> [SessionEffect] {
        guard phase == .tailing, generation == gen else { return [] }
        phase = .tappingStop
        schedule(timing.tapMillis, gen, due) { _ in self.finish(gen) }
        return [.keys(TypelessChord.press())]
    }

    private func finish(_ gen: Int) -> [SessionEffect] {
        guard phase == .tappingStop, generation == gen else { return [] }
        phase = .idle
        remoteEnded = false
        converter.reset()
        var effects: [SessionEffect] = [.keys(TypelessChord.release())]
        if hasPending {
            let samples = pendingSamples
            let ended = pendingEnded
            hasPending = false
            pendingSamples = []
            effects.append(contentsOf: beginSession(samples, alreadyEnded: ended))
        }
        return effects
    }

    private func schedule(_ delay: Int, _ gen: Int, _ from: Int, _ block: @escaping (Int) -> [SessionEffect]) {
        alarms.append(Alarm(due: from + delay, generation: gen, fire: block))
    }

    private func drain() -> [SessionEffect] {
        var out: [SessionEffect] = []
        while true {
            guard let index = alarms.indices.filter({ alarms[$0].generation == generation && alarms[$0].due <= now }).min(by: { alarms[$0].due < alarms[$1].due }) else { break }
            let alarm = alarms.remove(at: index)
            out.append(contentsOf: alarm.fire(alarm.due))
        }
        alarms.removeAll { $0.generation != generation && $0.due <= now }
        return out
    }

    private func emit(_ samples: [Int16]) -> [SessionEffect] {
        samples.isEmpty ? [] : [.pcm(samples)]
    }

    private func appendCap(_ existing: [Int16], _ more: [Int16]) -> [Int16] {
        let combined = existing + more
        if combined.count <= timing.maxPreRollSamples { return combined }
        return Array(combined.suffix(timing.maxPreRollSamples))
    }
}

public enum PlaybackRate {
    public static func supported(_ rate: Int) -> Bool { rate == 16_000 || rate == 44_100 || rate == 48_000 }
}

public struct AudioEndpoint: Equatable {
    public var uid: String
    public var name: String
    public var inputChannels: Int
    public var outputChannels: Int
    public init(uid: String, name: String, inputChannels: Int, outputChannels: Int) {
        self.uid = uid
        self.name = name
        self.inputChannels = inputChannels
        self.outputChannels = outputChannels
    }
}

public enum SinkChoice: Equatable {
    case openRemoteAudio(outputUid: String, inputUid: String, inputName: String)
    case blackHole2ch(outputUid: String, name: String)
    case missing
}

public enum VirtualMic {
    public static let openRemoteInputUID = "OpenRemoteAudio_UID"
    public static let openRemoteOutputUID = "OpenRemoteAudio_2_UID"
    public static let openRemoteInputName = "遥控器麦克风"
    public static let openRemoteOutputName = "遥控器麦克风（内部输出）"
    public static let blackHoleUID = "BlackHole2ch_UID"
    public static let blackHoleName = "BlackHole 2ch"

    public static func select(_ devices: [AudioEndpoint]) -> SinkChoice {
        let input = devices.first { $0.uid == openRemoteInputUID && $0.inputChannels > 0 }
        let output = devices.first { $0.uid == openRemoteOutputUID && $0.outputChannels > 0 }
        if let input, let output, input.name == openRemoteInputName {
            return .openRemoteAudio(outputUid: output.uid, inputUid: input.uid, inputName: input.name)
        }
        if let blackHole = devices.first(where: { $0.outputChannels > 0 && ($0.uid == blackHoleUID || $0.name == blackHoleName) }) {
            return .blackHole2ch(outputUid: blackHole.uid, name: blackHole.name)
        }
        return .missing
    }
}

public enum SystemAudioPolicy {
    public static let mayChangeDefaultInput = false
    public static let mayChangeDefaultOutput = false
    public static let forbiddenSelectors: Set<String> = ["dIn ", "dOut", "sOut"]
}

public enum AudioRetention {
    public static let persistsToDisk = false
}
