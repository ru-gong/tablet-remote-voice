// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice

import android.content.Context
import dev.rugong.tabletremotevoice.protocol.AndroidMacKey
import dev.rugong.tabletremotevoice.protocol.KeyPreset
import dev.rugong.tabletremotevoice.protocol.MappedEvent
import dev.rugong.tabletremotevoice.protocol.MappingAction
import dev.rugong.tabletremotevoice.protocol.MappingPressState
import dev.rugong.tabletremotevoice.protocol.MappingScheme
import dev.rugong.tabletremotevoice.protocol.MappingSchemes
import dev.rugong.tabletremotevoice.protocol.RemoteButton

object MappingStore {
    private const val FILE = "tablet_remote_voice"
    private const val TEXT = "mapping_schemes"
    private const val ACTIVE = "mapping_active"
    private const val ENABLED = "mapping_enabled"
    private val press = MappingPressState()
    private val down = mutableSetOf<RemoteButton>()

    fun load(context: Context) {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val schemes = MappingSchemes.decode(prefs.getString(TEXT, "").orEmpty()) ?: listOf(MappingSchemes.builtin())
        val active = prefs.getString(ACTIVE, null)
        val scheme = schemes.firstOrNull { it.name == active } ?: schemes.first()
        Hub.mappingEnabled = prefs.getBoolean(ENABLED, false)
        apply(context, schemes, scheme, Hub.mappingEnabled)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        if (!enabled) emit(press.releaseAll())
        down.clear()
        Hub.mappingEnabled = enabled
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
        Hub.update { copy(mappingEnabled = enabled) }
        Hub.log(if (enabled) "已启用映射。遥控器按键会送到 Mac，语音键仍只负责听写。" else "已停止映射。")
    }

    fun select(button: RemoteButton) {
        val action = Hub.mappingBindings[button] ?: MappingAction.Disabled
        Hub.update {
            copy(selectedButton = button.id, bindingLine = "${button.title}：${action.display()}", capturingShortcut = false)
        }
    }

    fun setPreset(context: Context, presetId: String) {
        val preset = KeyPreset.byId(presetId) ?: return
        val button = RemoteButton.fromId(Hub.state.value.selectedButton) ?: return
        if (!button.forwards) {
            Hub.log("语音键留给听写，不参与按键映射。")
            return
        }
        saveBinding(context, button, preset.action)
    }

    fun capture(context: Context, keyCode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean, meta: Boolean) {
        val button = RemoteButton.fromId(Hub.state.value.selectedButton) ?: return
        val action = AndroidMacKey.shortcut(keyCode, ctrl, alt, shift, meta)
        if (action == null) {
            Hub.log("这个平板按键没有对应的 Mac 键。请改用上面的常用目标。")
            return
        }
        saveBinding(context, button, action)
        Hub.update { copy(capturingShortcut = false) }
    }

    fun setCapturing(enabled: Boolean) {
        Hub.update { copy(capturingShortcut = enabled) }
        if (enabled) Hub.log("请在平板键盘上按下一个键。Ctrl、Alt、Shift、Meta 会记成 Mac 的修饰键。")
    }

    fun useScheme(context: Context, name: String) {
        val schemes = currentSchemes(context)
        val scheme = schemes.firstOrNull { it.name == name } ?: return
        emit(press.releaseAll())
        down.clear()
        apply(context, schemes, scheme, Hub.mappingEnabled)
    }

    fun saveScheme(context: Context, name: String) {
        val clean = name.trim().take(32).ifBlank { return }
        val schemes = currentSchemes(context).filter { it.name != clean } +
            MappingScheme(clean, Hub.mappingBindings)
        apply(context, schemes, schemes.last(), Hub.mappingEnabled)
        Hub.log("已保存方案「$clean」。")
    }

    fun exportText(context: Context): String = MappingSchemes.encode(currentSchemes(context))

    fun importText(context: Context, text: String) {
        val schemes = MappingSchemes.decode(text)
        if (schemes == null) {
            Hub.log("方案文本无法识别。")
            return
        }
        emit(press.releaseAll())
        down.clear()
        apply(context, schemes, schemes.last(), Hub.mappingEnabled)
        Hub.log("已导入 ${schemes.size} 个按键方案。")
    }

    fun edge(button: RemoteButton, downEdge: Boolean): List<MappedEvent> {
        if (!Hub.mappingEnabled || !button.forwards) return emptyList()
        if (downEdge) down += button else down -= button
        return press.consume(down.toSet(), Hub.mappingBindings)
    }

    private fun saveBinding(context: Context, button: RemoteButton, action: MappingAction) {
        val updated = Hub.mappingBindings.toMutableMap()
        updated[button] = action
        val schemes = currentSchemes(context).map { scheme ->
            if (scheme.name == Hub.state.value.activeScheme) MappingScheme(scheme.name, updated) else scheme
        }
        val active = schemes.first { it.name == Hub.state.value.activeScheme }
        apply(context, schemes, active, Hub.mappingEnabled)
        Hub.log("${button.title} → ${action.display()}")
    }

    private fun currentSchemes(context: Context): List<MappingScheme> {
        val text = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(TEXT, "").orEmpty()
        return MappingSchemes.decode(text) ?: listOf(MappingSchemes.builtin())
    }

    private fun apply(context: Context, schemes: List<MappingScheme>, active: MappingScheme, enabled: Boolean) {
        Hub.mappingBindings = active.bindings
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(TEXT, MappingSchemes.encode(schemes))
            .putString(ACTIVE, active.name)
            .putBoolean(ENABLED, enabled)
            .apply()
        val button = RemoteButton.fromId(Hub.state.value.selectedButton) ?: RemoteButton.OK
        val action = active.bindings[button] ?: MappingAction.Disabled
        Hub.update {
            copy(
                mappingEnabled = enabled,
                activeScheme = active.name,
                schemeNames = schemes.map { it.name },
                selectedButton = button.id,
                bindingLine = "${button.title}：${action.display()}",
            )
        }
    }

    private fun emit(events: List<MappedEvent>) {
        if (events.isNotEmpty()) MappingBus.handler?.invoke(events)
    }
}
