// SPDX-License-Identifier: GPL-3.0-only
// Button identities, preset targets, and the press state machine follow
// OpenRemoteAssistant (GPL-3.0-only): RemoteButton, KeyPreset, MappingAction,
// and MappingInputState. The tablet sees Android key codes; the Mac injects
// the same virtual-key targets.

package dev.rugong.tabletremotevoice.protocol

enum class RemoteButton(
    val id: String,
    val title: String,
    val androidKeyCode: Int,
    val forwards: Boolean,
) {
    POWER("power", "电源", 26, true),
    MICROPHONE("microphone", "语音", 135, false),
    UP("up", "上", 19, true),
    LEFT("left", "左", 21, true),
    OK("ok", "确认", 23, true),
    RIGHT("right", "右", 22, true),
    DOWN("down", "下", 20, true),
    BACK("back", "返回", 4, true),
    HOME("home", "主页", 3, true),
    MENU("menu", "菜单", 82, true),
    VOLUME_UP("volume_up", "音量＋", 24, true),
    VOLUME_DOWN("volume_down", "音量－", 25, true),
    TV("tv", "TV", 170, true),
    ;

    companion object {
        fun fromId(id: String): RemoteButton? = entries.firstOrNull { it.id == id }

        fun fromAndroidKey(keyCode: Int): RemoteButton? = when (keyCode) {
            66 -> OK
            231 -> MICROPHONE
            else -> entries.firstOrNull { it.androidKeyCode == keyCode }
        }
    }
}

object MacModifier {
    const val COMMAND = 1
    const val CONTROL = 2
    const val OPTION = 4
    const val SHIFT = 8
    const val FN = 16
    const val ALLOWED = COMMAND or CONTROL or OPTION or SHIFT or FN

    fun keyCode(flag: Int): Int = when (flag) {
        COMMAND -> 55
        CONTROL -> 59
        OPTION -> 58
        SHIFT -> 56
        FN -> 63
        else -> -1
    }
}

sealed interface MappingAction {
    data class Shortcut(val keyCode: Int, val modifiers: Int, val displayName: String) : MappingAction
    data class Modifier(val flag: Int) : MappingAction
    data class SystemKey(val code: Int) : MappingAction
    data object Disabled : MappingAction

    fun isValid(): Boolean = when (this) {
        is Shortcut -> keyCode in 0..126 &&
            keyCode !in MODIFIER_KEY_CODES &&
            modifiers and MacModifier.ALLOWED.inv() == 0 &&
            displayName.isNotBlank() &&
            displayName.length <= 64
        is Modifier -> MacModifier.keyCode(flag) >= 0
        is SystemKey -> code in SYSTEM_KEYS
        Disabled -> true
    }

    fun display(): String = when (this) {
        is Shortcut -> displayName
        is Modifier -> when (flag) {
            MacModifier.COMMAND -> "⌘ Command（按住）"
            MacModifier.CONTROL -> "⌃ Control（按住）"
            MacModifier.OPTION -> "⌥ Option（按住）"
            MacModifier.SHIFT -> "⇧ Shift（按住）"
            MacModifier.FN -> "Fn（软件按住）"
            else -> "不支持的修饰键"
        }
        is SystemKey -> when (code) {
            0 -> "音量＋"
            1 -> "音量－"
            7 -> "静音"
            16 -> "播放 / 暂停"
            else -> "媒体键 $code"
        }
        Disabled -> "不执行动作"
    }

    companion object {
        private val MODIFIER_KEY_CODES = setOf(54, 55, 56, 57, 58, 59, 60, 61, 62, 63)
        private val SYSTEM_KEYS = setOf(0, 1, 7, 16)
    }
}

data class KeyPreset(val id: String, val title: String, val action: MappingAction) {
    companion object {
        private fun key(id: String, title: String, code: Int, modifiers: Int = 0) =
            KeyPreset(id, title, MappingAction.Shortcut(code, modifiers, title))

        val all: List<KeyPreset> = listOf(
            key("return", "Return ↩", 36),
            key("escape", "Esc ⎋", 53),
            key("space", "空格", 49),
            key("tab", "Tab ⇥", 48),
            key("delete", "Delete ⌫", 51),
            key("up", "↑", 126),
            key("down", "↓", 125),
            key("left", "←", 123),
            key("right", "→", 124),
            key("home", "Home ↖", 115),
            key("copy", "⌘ C · 复制", 8, MacModifier.COMMAND),
            key("paste", "⌘ V · 粘贴", 9, MacModifier.COMMAND),
            key("cut", "⌘ X · 剪切", 7, MacModifier.COMMAND),
            key("undo", "⌘ Z · 撤销", 6, MacModifier.COMMAND),
            key("select_all", "⌘ A · 全选", 0, MacModifier.COMMAND),
            key("app_switch", "⌘ Tab · 切换应用", 48, MacModifier.COMMAND),
            key("spotlight", "⌘ 空格 · Spotlight", 49, MacModifier.COMMAND),
            key("context_menu", "⇧ F10 · 菜单", 109, MacModifier.SHIFT),
            key("screenshot", "⇧ ⌘ 4 · 区域截图", 21, MacModifier.SHIFT or MacModifier.COMMAND),
            KeyPreset("fn", "Fn（软件按住）", MappingAction.Modifier(MacModifier.FN)),
            KeyPreset("volume_up", "音量＋", MappingAction.SystemKey(0)),
            KeyPreset("volume_down", "音量－", MappingAction.SystemKey(1)),
            KeyPreset("mute", "静音", MappingAction.SystemKey(7)),
            KeyPreset("play_pause", "播放 / 暂停", MappingAction.SystemKey(16)),
            KeyPreset("disabled", "不执行动作", MappingAction.Disabled),
        )

        fun byId(id: String): KeyPreset? = all.firstOrNull { it.id == id }
    }
}

object MappingDefaults {
    const val NAME = "方向与确认"

    fun bindings(): Map<RemoteButton, MappingAction> {
        val presets = mapOf(
            RemoteButton.UP to "up",
            RemoteButton.DOWN to "down",
            RemoteButton.LEFT to "left",
            RemoteButton.RIGHT to "right",
            RemoteButton.OK to "return",
            RemoteButton.BACK to "escape",
            RemoteButton.HOME to "home",
            RemoteButton.MENU to "context_menu",
            RemoteButton.VOLUME_UP to "volume_up",
            RemoteButton.VOLUME_DOWN to "volume_down",
        )
        return RemoteButton.entries.associateWith { button ->
            presets[button]?.let { KeyPreset.byId(it)?.action } ?: MappingAction.Disabled
        }
    }
}

enum class MappedKind { KEYBOARD, SYSTEM }

data class MappedEvent(
    val kind: MappedKind,
    val down: Boolean,
    val code: Int,
    val flags: Int,
)

/**
 * Each physical button keeps the action it had when it went down.
 * Shared modifiers stay down until the last owner releases them.
 */
class MappingPressState {
    private val physical = mutableSetOf<RemoteButton>()
    private val held = mutableMapOf<RemoteButton, MappingAction>()

    fun consume(down: Set<RemoteButton>, mappings: Map<RemoteButton, MappingAction>): List<MappedEvent> {
        val pressed = down.filter { it.forwards }.toSet()
        val before = output(held)
        physical.filter { it !in pressed }.forEach { held.remove(it) }
        pressed.filter { it !in physical }.forEach { button ->
            val action = mappings[button] ?: MappingAction.Disabled
            if (action.isValid()) held[button] = action
        }
        physical.clear()
        physical.addAll(pressed)
        return transition(before, output(held))
    }

    fun releaseAll(): List<MappedEvent> {
        val before = output(held)
        held.clear()
        physical.clear()
        return transition(before, Output())
    }

    private data class Output(
        val keys: Set<Int> = emptySet(),
        val systemKeys: Set<Int> = emptySet(),
        val flags: Int = 0,
    )

    private fun output(actions: Map<RemoteButton, MappingAction>): Output {
        val keys = mutableSetOf<Int>()
        val system = mutableSetOf<Int>()
        var flags = 0
        actions.values.forEach { action ->
            when (action) {
                is MappingAction.Shortcut -> {
                    keys += action.keyCode
                    flags = flags or action.modifiers
                }
                is MappingAction.Modifier -> flags = flags or action.flag
                is MappingAction.SystemKey -> system += action.code
                MappingAction.Disabled -> Unit
            }
        }
        return Output(keys, system, flags)
    }

    private fun transition(old: Output, new: Output): List<MappedEvent> {
        val result = mutableListOf<MappedEvent>()
        old.keys.subtract(new.keys).sorted().forEach { code ->
            result += MappedEvent(MappedKind.KEYBOARD, false, code, old.flags)
        }
        old.systemKeys.subtract(new.systemKeys).sorted().forEach { code ->
            result += MappedEvent(MappedKind.SYSTEM, false, code, 0)
        }
        var flags = old.flags
        modifierOrder.reversed().forEach { flag ->
            if (old.flags and flag != 0 && new.flags and flag == 0) {
                flags = flags and flag.inv()
                val code = MacModifier.keyCode(flag)
                if (code >= 0) result += MappedEvent(MappedKind.KEYBOARD, false, code, flags)
            }
        }
        modifierOrder.forEach { flag ->
            if (old.flags and flag == 0 && new.flags and flag != 0) {
                flags = flags or flag
                val code = MacModifier.keyCode(flag)
                if (code >= 0) result += MappedEvent(MappedKind.KEYBOARD, true, code, flags)
            }
        }
        new.keys.subtract(old.keys).sorted().forEach { code ->
            result += MappedEvent(MappedKind.KEYBOARD, true, code, new.flags)
        }
        new.systemKeys.subtract(old.systemKeys).sorted().forEach { code ->
            result += MappedEvent(MappedKind.SYSTEM, true, code, 0)
        }
        return result
    }

    companion object {
        private val modifierOrder = listOf(
            MacModifier.CONTROL,
            MacModifier.OPTION,
            MacModifier.SHIFT,
            MacModifier.COMMAND,
            MacModifier.FN,
        )
    }
}

data class MappingScheme(val name: String, val bindings: Map<RemoteButton, MappingAction>)

object MappingSchemes {
    fun builtin(): MappingScheme = MappingScheme(MappingDefaults.NAME, MappingDefaults.bindings())

    fun encode(schemes: List<MappingScheme>): String = schemes.joinToString("\n") { scheme ->
        buildString {
            append("scheme ").append(sanitize(scheme.name)).append('\n')
            RemoteButton.entries.forEach { button ->
                append(button.id).append(' ').append(encodeAction(scheme.bindings[button] ?: MappingAction.Disabled)).append('\n')
            }
        }
    }.trim()

    fun decode(text: String): List<MappingScheme>? {
        val schemes = mutableListOf<MappingScheme>()
        var name: String? = null
        var bindings: MutableMap<RemoteButton, MappingAction> =
            RemoteButton.entries.associateWith { MappingAction.Disabled }.toMutableMap()
        fun finish() {
            val current = name ?: return
            if (current.isBlank()) return
            schemes += MappingScheme(current, bindings.toMap())
        }
        text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
            if (line.startsWith("scheme ")) {
                finish()
                name = line.removePrefix("scheme ").trim().take(32)
                bindings = RemoteButton.entries.associateWith<RemoteButton, MappingAction> { MappingAction.Disabled }.toMutableMap()
            } else {
                val parts = line.split(' ')
                val button = RemoteButton.fromId(parts.firstOrNull().orEmpty()) ?: return null
                bindings[button] = decodeAction(parts.drop(1)) ?: return null
            }
        }
        finish()
        if (schemes.isEmpty() || schemes.any { scheme -> scheme.bindings.values.any { !it.isValid() } }) return null
        return schemes
    }

    private fun encodeAction(action: MappingAction): String = when (action) {
        is MappingAction.Shortcut -> "shortcut ${action.keyCode} ${action.modifiers} ${sanitize(action.displayName)}"
        is MappingAction.Modifier -> "modifier ${action.flag}"
        is MappingAction.SystemKey -> "system ${action.code}"
        MappingAction.Disabled -> "disabled"
    }

    private fun decodeAction(parts: List<String>): MappingAction? = when (parts.firstOrNull()) {
        "disabled" -> MappingAction.Disabled
        "modifier" -> parts.getOrNull(1)?.toIntOrNull()?.let { MappingAction.Modifier(it) }
        "system" -> parts.getOrNull(1)?.toIntOrNull()?.let { MappingAction.SystemKey(it) }
        "shortcut" -> {
            val code = parts.getOrNull(1)?.toIntOrNull() ?: return null
            val flags = parts.getOrNull(2)?.toIntOrNull() ?: return null
            val display = parts.drop(3).joinToString(" ").ifBlank { return null }
            MappingAction.Shortcut(code, flags, display)
        }
        else -> null
    }

    private fun sanitize(name: String): String =
        name.replace('\n', ' ').replace('\r', ' ').trim().take(32).ifBlank { "未命名" }
}

/**
 * The RC003-MS confirm key is HID usage 0x28. Android reports it as
 * DPAD_CENTER (23) or ENTER (66). The Mac key is Return, virtual key 36.
 * This does not depend on a saved mapping scheme.
 */
object ConfirmEnter {
    const val MAC_RETURN = 36

    fun event(androidKeyCode: Int, keyUp: Boolean, repeatCount: Int): MappedEvent? {
        if (repeatCount > 0 || RemoteButton.fromAndroidKey(androidKeyCode) != RemoteButton.OK) return null
        return MappedEvent(MappedKind.KEYBOARD, !keyUp, MAC_RETURN, 0)
    }
}

object AndroidMacKey {
    fun shortcut(keyCode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean, meta: Boolean): MappingAction? {
        val mac = MAC_FROM_ANDROID[keyCode] ?: return null
        var flags = 0
        if (meta) flags = flags or MacModifier.COMMAND
        if (ctrl) flags = flags or MacModifier.CONTROL
        if (alt) flags = flags or MacModifier.OPTION
        if (shift) flags = flags or MacModifier.SHIFT
        val name = display(keyCode, ctrl, alt, shift, meta)
        val action = MappingAction.Shortcut(mac, flags, name)
        return action.takeIf { it.isValid() }
    }

    private fun display(keyCode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean, meta: Boolean): String {
        val parts = mutableListOf<String>()
        if (ctrl) parts += "⌃"
        if (alt) parts += "⌥"
        if (shift) parts += "⇧"
        if (meta) parts += "⌘"
        parts += LABELS[keyCode] ?: "键$keyCode"
        return parts.joinToString(" ")
    }

    private val LABELS = mapOf(
        29 to "A", 30 to "B", 31 to "C", 32 to "D", 33 to "E", 34 to "F", 35 to "G", 36 to "H",
        37 to "I", 38 to "J", 39 to "K", 40 to "L", 41 to "M", 42 to "N", 43 to "O", 44 to "P",
        45 to "Q", 46 to "R", 47 to "S", 48 to "T", 49 to "U", 50 to "V", 51 to "W", 52 to "X",
        53 to "Y", 54 to "Z", 62 to "空格", 66 to "Return", 67 to "Delete", 61 to "Tab", 111 to "Esc",
        19 to "↑", 20 to "↓", 21 to "←", 22 to "→",
    )

    private val MAC_FROM_ANDROID = mapOf(
        29 to 0, 30 to 11, 31 to 8, 32 to 2, 33 to 14, 34 to 3, 35 to 5, 36 to 4,
        37 to 34, 38 to 38, 39 to 40, 40 to 37, 41 to 46, 42 to 45, 43 to 31, 44 to 35,
        45 to 12, 46 to 15, 47 to 1, 48 to 17, 49 to 32, 50 to 9, 51 to 13, 52 to 7,
        53 to 16, 54 to 6, 62 to 49, 66 to 36, 67 to 51, 61 to 48, 111 to 53,
        19 to 126, 20 to 125, 21 to 123, 22 to 124,
    )
}
