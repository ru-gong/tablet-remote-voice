// SPDX-License-Identifier: GPL-3.0-only
// Writes only to an explicitly selected virtual output.
// This file does not call AudioObjectSetPropertyData, and it never changes
// the system default input, output, or system output.

import AudioToolbox
import CoreAudio
import Foundation
import TabletVoiceCore

struct HalDevice {
    var endpoint: AudioEndpoint
    var id: AudioDeviceID
    var sampleRate: Int
}

enum CoreAudioCatalog {
    static func devices() -> [HalDevice] {
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDevices,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var size: UInt32 = 0
        let system = AudioObjectID(kAudioObjectSystemObject)
        guard AudioObjectGetPropertyDataSize(system, &address, 0, nil, &size) == noErr, size > 0 else { return [] }
        let count = Int(size) / MemoryLayout<AudioDeviceID>.size
        var ids = [AudioDeviceID](repeating: 0, count: count)
        guard AudioObjectGetPropertyData(system, &address, 0, nil, &size, &ids) == noErr else { return [] }
        var found = ids.compactMap(describe)
        // Hidden virtual outputs (OpenRemoteAudio_2_UID) are omitted from
        // kAudioHardwarePropertyDevices; look them up by well-known UID.
        let known = [
            VirtualMic.openRemoteInputUID,
            VirtualMic.openRemoteOutputUID,
            VirtualMic.blackHoleUID,
        ]
        let have = Set(found.map(\.endpoint.uid))
        for uid in known where !have.contains(uid) {
            if let extra = describe(translate(uid: uid)) {
                found.append(extra)
            }
        }
        return found
    }

    private static func translate(uid: String) -> AudioDeviceID? {
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyTranslateUIDToDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var cfUID = uid as CFString
        var id = AudioDeviceID(kAudioObjectUnknown)
        var size = UInt32(MemoryLayout<AudioDeviceID>.size)
        let err = withUnsafePointer(to: &cfUID) { pointer in
            AudioObjectGetPropertyData(
                AudioObjectID(kAudioObjectSystemObject),
                &address,
                UInt32(MemoryLayout<CFString>.size),
                pointer,
                &size,
                &id
            )
        }
        guard err == noErr, id != kAudioObjectUnknown else { return nil }
        return id
    }

    private static func describe(_ id: AudioDeviceID?) -> HalDevice? {
        guard let id, id != kAudioObjectUnknown else { return nil }
        return HalDevice(
            endpoint: AudioEndpoint(
                uid: stringProperty(id, kAudioDevicePropertyDeviceUID) ?? "",
                name: stringProperty(id, kAudioObjectPropertyName) ?? "",
                inputChannels: channels(id, kAudioObjectPropertyScopeInput),
                outputChannels: channels(id, kAudioObjectPropertyScopeOutput)
            ),
            id: id,
            sampleRate: nominalRate(id)
        )
    }

    /// Read-only. Used to warn when the virtual input is already the default.
    static func defaultInputUID() -> String? {
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultInputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var id = AudioDeviceID(kAudioObjectUnknown)
        var size = UInt32(MemoryLayout<AudioDeviceID>.size)
        guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &address, 0, nil, &size, &id) == noErr,
              id != kAudioObjectUnknown else { return nil }
        return stringProperty(id, kAudioDevicePropertyDeviceUID)
    }

    static func defaultOutputUID() -> String? {
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultOutputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var id = AudioDeviceID(kAudioObjectUnknown)
        var size = UInt32(MemoryLayout<AudioDeviceID>.size)
        guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &address, 0, nil, &size, &id) == noErr,
              id != kAudioObjectUnknown else { return nil }
        return stringProperty(id, kAudioDevicePropertyDeviceUID)
    }

    private static func stringProperty(_ id: AudioObjectID, _ selector: AudioObjectPropertySelector) -> String? {
        var address = AudioObjectPropertyAddress(
            mSelector: selector,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var value: Unmanaged<CFString>?
        var size = UInt32(MemoryLayout<Unmanaged<CFString>?>.size)
        guard AudioObjectGetPropertyData(id, &address, 0, nil, &size, &value) == noErr else { return nil }
        return value?.takeUnretainedValue() as String?
    }

    private static func nominalRate(_ id: AudioDeviceID) -> Int {
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyNominalSampleRate,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var rate: Float64 = 0
        var size = UInt32(MemoryLayout<Float64>.size)
        guard AudioObjectGetPropertyData(id, &address, 0, nil, &size, &rate) == noErr else { return 0 }
        return Int(rate.rounded())
    }

    private static func channels(_ id: AudioDeviceID, _ scope: AudioObjectPropertyScope) -> Int {
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyStreamConfiguration,
            mScope: scope,
            mElement: kAudioObjectPropertyElementMain
        )
        var size: UInt32 = 0
        guard AudioObjectGetPropertyDataSize(id, &address, 0, nil, &size) == noErr, size > 0 else { return 0 }
        let raw = UnsafeMutableRawPointer.allocate(byteCount: Int(size), alignment: MemoryLayout<AudioBufferList>.alignment)
        defer { raw.deallocate() }
        guard AudioObjectGetPropertyData(id, &address, 0, nil, &size, raw) == noErr else { return 0 }
        let list = raw.bindMemory(to: AudioBufferList.self, capacity: 1)
        let buffers = UnsafeMutableAudioBufferListPointer(list)
        return buffers.reduce(0) { $0 + Int($1.mNumberChannels) }
    }
}

final class VirtualMicPlayer {
    private var queue: AudioQueueRef?
    private let lock = NSLock()
    private var pending: [Int16] = []
    private(set) var outputUID: String?
    private(set) var sampleRate: Int = 0
    private static let outputCallback: AudioQueueOutputCallback = { user, queue, buffer in
        guard let user else { return }
        let player = Unmanaged<VirtualMicPlayer>.fromOpaque(user).takeUnretainedValue()
        player.fill(queue, buffer)
    }

    func start(device: HalDevice) -> String? {
        stop()
        guard PlaybackRate.supported(device.sampleRate) else {
            return "虚拟设备采样率是 \(device.sampleRate) Hz，目前只播放 16000、44100 或 48000。没有改用扬声器。"
        }
        var format = AudioStreamBasicDescription(
            mSampleRate: Float64(device.sampleRate),
            mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kLinearPCMFormatFlagIsSignedInteger | kLinearPCMFormatFlagIsPacked,
            mBytesPerPacket: 4,
            mFramesPerPacket: 1,
            mBytesPerFrame: 4,
            mChannelsPerFrame: 2,
            mBitsPerChannel: 16,
            mReserved: 0
        )
        var created: AudioQueueRef?
        let status = AudioQueueNewOutput(&format, Self.outputCallback, Unmanaged.passUnretained(self).toOpaque(), nil, nil, 0, &created)
        guard status == noErr, let created else { return "无法建立虚拟音频输出（\(status)）。" }
        let uidObject = device.endpoint.uid as CFString
        var token = Unmanaged.passUnretained(uidObject)
        let routed = withExtendedLifetime(uidObject) {
            AudioQueueSetProperty(
                created,
                kAudioQueueProperty_CurrentDevice,
                &token,
                UInt32(MemoryLayout<Unmanaged<CFString>>.size)
            )
        }
        guard routed == noErr else {
            AudioQueueDispose(created, true)
            return "无法把播放绑定到 \(device.endpoint.name)，已停止。不会改用系统默认输出。"
        }
        queue = created
        outputUID = device.endpoint.uid
        sampleRate = device.sampleRate
        for _ in 0..<4 {
            var buffer: AudioQueueBufferRef?
            guard AudioQueueAllocateBuffer(created, 4_096, &buffer) == noErr, let buffer else {
                stop()
                return "无法分配音频缓冲。"
            }
            fill(created, buffer)
        }
        guard AudioQueueStart(created, nil) == noErr else {
            stop()
            return "虚拟音频队列没有启动。不会改用扬声器。"
        }
        return nil
    }

    func enqueue(_ samples: [Int16]) {
        lock.lock()
        pending.append(contentsOf: samples)
        if pending.count > 48_000 * 5 {
            pending.removeFirst(pending.count - 48_000 * 5)
        }
        lock.unlock()
    }

    func stop() {
        if let queue {
            AudioQueueStop(queue, true)
            AudioQueueDispose(queue, true)
        }
        queue = nil
        outputUID = nil
        lock.lock()
        pending.removeAll()
        lock.unlock()
    }

    private func fill(_ queue: AudioQueueRef, _ buffer: AudioQueueBufferRef) {
        let frames = Int(buffer.pointee.mAudioDataBytesCapacity) / 4
        let dest = buffer.pointee.mAudioData.assumingMemoryBound(to: Int16.self)
        lock.lock()
        let count = min(frames, pending.count)
        if count > 0 {
            for index in 0..<count {
                dest[index * 2] = pending[index]
                dest[index * 2 + 1] = pending[index]
            }
            pending.removeFirst(count)
        }
        lock.unlock()
        if count < frames {
            for index in count..<frames {
                dest[index * 2] = 0
                dest[index * 2 + 1] = 0
            }
        }
        buffer.pointee.mAudioDataByteSize = UInt32(frames * 4)
        AudioQueueEnqueueBuffer(queue, buffer, 0, nil)
    }
}
