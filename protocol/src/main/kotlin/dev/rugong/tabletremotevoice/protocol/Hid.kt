// SPDX-License-Identifier: GPL-3.0-only
// Pure decision for which Bluetooth HID keys the tablet swallows while
// 网易 UU远程 is in front. The AccessibilityService applies this decision.

package dev.rugong.tabletremotevoice.protocol

enum class HidMatch { EXACT, ADDRESS, NAME_ONLY, UNRELATED }

object HidPolicy {
    /** android.view.KeyEvent.KEYCODE_F5. The voice key shows up as keyboard F5. */
    const val KEYCODE_F5 = 135

    const val UU_PACKAGE = "com.netease.uuremote"

    fun nameLooksLikeRc003(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val latin = name.lowercase()
        return latin.contains("rc003") || latin.contains("miom") || name.contains("蓝牙语音遥控器")
    }

    fun shouldConsume(
        match: HidMatch,
        keyCode: Int,
        foregroundPackages: Set<String>,
        voiceHoldActive: Boolean,
        watchedPackages: Set<String> = setOf(UU_PACKAGE),
    ): Boolean {
        if (match == HidMatch.UNRELATED) return false
        val voiceKey = keyCode == KEYCODE_F5
        if (match == HidMatch.NAME_ONLY) return voiceKey
        val uuInFront = foregroundPackages.any { it in watchedPackages }
        return voiceKey || voiceHoldActive || uuInFront
    }
}

data class BondedHint(val address: String, val name: String, val le: Boolean)

sealed interface RemotePick {
    data class One(val address: String) : RemotePick
    data class Choose(val options: List<BondedHint>) : RemotePick
    data object None : RemotePick
}

object RemotePicker {
    fun select(devices: List<BondedHint>): RemotePick {
        val le = devices.filter { it.le && it.address.isNotBlank() }.distinctBy { it.address.uppercase() }
        if (le.isEmpty()) return RemotePick.None
        val strong = le.filter { HidPolicy.nameLooksLikeRc003(it.name) }
        return when {
            strong.size == 1 -> RemotePick.One(strong[0].address)
            strong.size > 1 -> RemotePick.Choose(strong)
            else -> RemotePick.Choose(le)
        }
    }
}
