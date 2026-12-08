// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MappingTest {
    @Test
    fun defaultOkPressSendsReturnAndRelease() {
        val state = MappingPressState()
        val down = state.consume(setOf(RemoteButton.OK), MappingDefaults.bindings())
        assertEquals(listOf(MappedEvent(MappedKind.KEYBOARD, true, 36, 0)), down)
        val up = state.consume(emptySet(), MappingDefaults.bindings())
        assertEquals(listOf(MappedEvent(MappedKind.KEYBOARD, false, 36, 0)), up)
    }

    @Test
    fun confirmAlwaysTypesMacReturnWithoutASavedScheme() {
        assertEquals(
            MappedEvent(MappedKind.KEYBOARD, true, ConfirmEnter.MAC_RETURN, 0),
            ConfirmEnter.event(23, keyUp = false, repeatCount = 0),
        )
        assertEquals(
            MappedEvent(MappedKind.KEYBOARD, false, ConfirmEnter.MAC_RETURN, 0),
            ConfirmEnter.event(66, keyUp = true, repeatCount = 0),
        )
        assertEquals(null, ConfirmEnter.event(23, keyUp = false, repeatCount = 1))
        assertEquals(null, ConfirmEnter.event(19, keyUp = false, repeatCount = 0))
        assertEquals(null, ConfirmEnter.event(135, keyUp = false, repeatCount = 0))
    }

    @Test
    fun voiceKeyIsNotForwarded() {
        assertFalse(RemoteButton.MICROPHONE.forwards)
        assertEquals(RemoteButton.MICROPHONE, RemoteButton.fromAndroidKey(135))
        val state = MappingPressState()
        assertTrue(state.consume(setOf(RemoteButton.MICROPHONE), MappingDefaults.bindings()).isEmpty())
    }

    @Test
    fun schemesRoundTripAndKeepTheBuiltinName() {
        val extra = MappingScheme("剪贴板", MappingDefaults.bindings().toMutableMap().also {
            it[RemoteButton.OK] = KeyPreset.byId("paste")!!.action
        })
        val text = MappingSchemes.encode(listOf(MappingSchemes.builtin(), extra))
        val decoded = MappingSchemes.decode(text)
        assertEquals(listOf(MappingDefaults.NAME, "剪贴板"), decoded?.map { it.name })
        assertEquals(KeyPreset.byId("paste")!!.action, decoded?.get(1)?.bindings?.get(RemoteButton.OK))
        assertEquals(null, MappingSchemes.decode("not a scheme"))
    }

    @Test
    fun recordedAndroidKeyBecomesAMacShortcut() {
        val action = AndroidMacKey.shortcut(31, ctrl = false, alt = false, shift = false, meta = true)
        assertEquals(MappingAction.Shortcut(8, MacModifier.COMMAND, "⌘ C"), action)
    }
}
