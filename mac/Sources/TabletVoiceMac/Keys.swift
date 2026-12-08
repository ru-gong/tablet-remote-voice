// SPDX-License-Identifier: GPL-3.0-only

import ApplicationServices
import CoreGraphics
import Foundation
import TabletVoiceCore

enum KeyInjector {
    /// kVK_RightOption
    static let rightOptionKeyCode: CGKeyCode = 0x3D
    /// NX_DEVICERALTKEYMASK — marks the Option event as the right-hand key.
    static let deviceRightAltMask = CGEventFlags(rawValue: 0x00000040)

    static func trusted(prompt: Bool) -> Bool {
        guard prompt else { return AXIsProcessTrusted() }
        let key = kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String
        let options = [key: true] as CFDictionary
        return AXIsProcessTrustedWithOptions(options)
    }

    /// Posts the chord described by the pure session. The function flag is rejected
    /// so Fn is never synthesized. On any failure, forces Right Option keyUp.
    static func post(_ keys: [SyntheticKey]) -> Bool {
        guard trusted(prompt: false) else {
            forceReleaseRightOption()
            return false
        }
        let source = CGEventSource(stateID: .hidSystemState)
        for key in keys {
            if key.function {
                forceReleaseRightOption()
                return false
            }
            guard let event = CGEvent(
                keyboardEventSource: source,
                virtualKey: CGKeyCode(key.code.rawValue),
                keyDown: key.down
            ) else {
                forceReleaseRightOption()
                return false
            }
            var flags = CGEventFlags()
            if key.control { flags.insert(.maskControl) }
            if key.option { flags.insert(.maskAlternate) }
            if key.shift { flags.insert(.maskShift) }
            if key.rightAlternate { flags.insert(deviceRightAltMask) }
            event.flags = flags
            event.post(tap: .cghidEventTap)
        }
        return true
    }

    /// Best-effort Right Option keyUp with clear flags. Safe to call often.
    static func forceReleaseRightOption() {
        guard trusted(prompt: false) else { return }
        guard let source = CGEventSource(stateID: .hidSystemState),
              let event = CGEvent(
                keyboardEventSource: source,
                virtualKey: rightOptionKeyCode,
                keyDown: false
              )
        else { return }
        event.flags = []
        event.post(tap: .cghidEventTap)
    }

    /// One Return key for the RC003 confirm button. Not the general mapping injector.
    static func postReturn(down: Bool) -> Bool {
        guard trusted(prompt: false) else { return false }
        guard let source = CGEventSource(stateID: .hidSystemState),
              let event = CGEvent(keyboardEventSource: source, virtualKey: CGKeyCode(36), keyDown: down)
        else { return false }
        event.setIntegerValueField(.keyboardEventAutorepeat, value: 0)
        event.post(tap: .cghidEventTap)
        return true
    }
}
