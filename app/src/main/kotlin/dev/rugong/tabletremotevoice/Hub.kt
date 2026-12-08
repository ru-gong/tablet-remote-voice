// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice

import android.content.Context
import dev.rugong.tabletremotevoice.protocol.RelayCodec
import dev.rugong.tabletremotevoice.protocol.RelaySettings
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

object Hub {
    data class Choice(val name: String, val address: String)

    data class State(
        val running: Boolean = false,
        val status: String = "还没有开始监听。",
        val identity: String = "未读取遥控器身份。",
        val lan: String = "还没有在当前链路发现 Mac。",
        val relay: String = "中继未配置，不会连接任何服务器。",
        val isolation: String = "无障碍服务未开启。UU 远程在前台时，遥控器按键仍会进到 UU。",
        val foreground: String = "前台应用：还没看到。",
        val lastKey: String = "还没有看到按键。",
        val diagnostic: Boolean = false,
        val atvvBlocked: Boolean = false,
        val shellReady: Boolean = false,
        val tabletMicFallback: Boolean = false,
        val mappingEnabled: Boolean = false,
        val activeScheme: String = "方向与确认",
        val schemeNames: List<String> = listOf("方向与确认"),
        val selectedButton: String = "ok",
        val bindingLine: String = "确认：Return ↩",
        val capturingShortcut: Boolean = false,
        val choices: List<Choice> = emptyList(),
        val log: List<String> = emptyList(),
    )

    val state = MutableStateFlow(State())
    val voiceHold = AtomicBoolean(false)

    @Volatile
    var boundAddress: String? = null

    @Volatile
    var atvvReady: Boolean = false

    @Volatile
    var shellReady: Boolean = false

    @Volatile
    var mappingEnabled: Boolean = false

    @Volatile
    var mappingBindings: Map<dev.rugong.tabletremotevoice.protocol.RemoteButton, dev.rugong.tabletremotevoice.protocol.MappingAction> =
        dev.rugong.tabletremotevoice.protocol.MappingDefaults.bindings()

    fun update(block: State.() -> State) {
        state.value = state.value.block()
    }

    fun log(line: String) {
        update {
            copy(log = (listOf(line) + log).take(12), status = line)
        }
    }
}

object Prefs {
    private const val FILE = "tablet_remote_voice"

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun diagnostic(context: Context): Boolean = prefs(context).getBoolean("diagnostic", false)

    fun setDiagnostic(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("diagnostic", enabled).apply()
        Hub.update { copy(diagnostic = enabled) }
    }

    fun extraPackages(context: Context): Set<String> =
        prefs(context).getString("extra_packages", "").orEmpty()
            .split(',', '，', ' ', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != HubIsolation.UU }
            .toSet()

    fun extraPackagesText(context: Context): String =
        prefs(context).getString("extra_packages", "").orEmpty()

    fun setExtraPackages(context: Context, text: String) {
        prefs(context).edit().putString("extra_packages", text.trim()).apply()
    }

    fun relaySettings(context: Context): RelaySettings = RelaySettings(
        host = prefs(context).getString("relay_host", "").orEmpty(),
        port = prefs(context).getInt("relay_port", RelayCodec.DEFAULT_PORT),
        token = prefs(context).getString("relay_token", "").orEmpty(),
        certSha256 = prefs(context).getString("relay_pin", "").orEmpty(),
    )

    fun tabletMicFallback(context: Context): Boolean = prefs(context).getBoolean("tablet_mic_fallback", false)

    fun setTabletMicFallback(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("tablet_mic_fallback", enabled).apply()
        Hub.update { copy(tabletMicFallback = enabled) }
    }

    fun setRelay(context: Context, host: String, port: String, token: String, pin: String) {
        val parsed = port.toIntOrNull() ?: RelayCodec.DEFAULT_PORT
        prefs(context).edit()
            .putString("relay_host", host.trim())
            .putInt("relay_port", parsed)
            .putString("relay_token", token.trim())
            .putString("relay_pin", pin.trim())
            .apply()
        Hub.update { copy(relay = relaySettings(context).describe()) }
    }

    fun installationId(context: Context): ByteArray {
        val existing = prefs(context).getString("installation_id", null)
        if (existing != null && existing.length == 32) {
            return existing.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
        val bytes = UUID.randomUUID().let { id ->
            ByteArray(16).also { out ->
                val msb = id.mostSignificantBits
                val lsb = id.leastSignificantBits
                for (i in 0 until 8) out[i] = (msb ushr (56 - 8 * i)).toByte()
                for (i in 0 until 8) out[8 + i] = (lsb ushr (56 - 8 * i)).toByte()
            }
        }
        prefs(context).edit().putString("installation_id", bytes.joinToString("") { "%02x".format(it) }).apply()
        return bytes
    }
}

object HubIsolation {
    const val UU = "com.netease.uuremote"
}

object MappingBus {
    @Volatile
    var handler: ((List<dev.rugong.tabletremotevoice.protocol.MappedEvent>) -> Unit)? = null
}

object VoiceKeyBus {
    @Volatile
    var handler: ((Boolean) -> Unit)? = null

    fun voiceKey(down: Boolean) {
        handler?.invoke(down)
    }
}
