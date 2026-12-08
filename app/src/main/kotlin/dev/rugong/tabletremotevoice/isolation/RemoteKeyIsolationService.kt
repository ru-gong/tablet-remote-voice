// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.isolation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import dev.rugong.tabletremotevoice.Hub
import dev.rugong.tabletremotevoice.HubIsolation
import dev.rugong.tabletremotevoice.MappingBus
import dev.rugong.tabletremotevoice.MappingStore
import dev.rugong.tabletremotevoice.Prefs
import dev.rugong.tabletremotevoice.VoiceKeyBus
import dev.rugong.tabletremotevoice.protocol.HidMatch
import dev.rugong.tabletremotevoice.protocol.HidPolicy
import dev.rugong.tabletremotevoice.protocol.Rc003Profile
import dev.rugong.tabletremotevoice.protocol.ConfirmEnter
import dev.rugong.tabletremotevoice.protocol.RemoteButton
import dev.rugong.tabletremotevoice.protocol.TalkEdge
import dev.rugong.tabletremotevoice.protocol.VoiceInput

class RemoteKeyIsolationService : AccessibilityService() {
    private var lastForeground: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        check(KeyEvent.KEYCODE_F5 == HidPolicy.KEYCODE_F5) {
            "KEYCODE_F5 与协议常量不一致。"
        }
        serviceInfo = serviceInfo.apply {
            flags = flags or
                AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            eventTypes = eventTypes or
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED
        }
        Hub.update {
            copy(isolation = "无障碍服务已开启。UU 在前台时会吞掉这只遥控器的 HID 按键；语音键 F5 只要认得出遥控器就会吞掉。")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        if (pkg == packageName) return
        lastForeground = pkg
        Hub.update { copy(foreground = "前台应用：$pkg") }
    }

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val device = event.device
        val address = device?.let(::bluetoothAddress)
        val match = when {
            device == null -> HidMatch.UNRELATED
            device.vendorId == Rc003Profile.VENDOR_ID && device.productId == Rc003Profile.PRODUCT_ID -> HidMatch.EXACT
            Hub.boundAddress != null && address != null && address.equals(Hub.boundAddress, ignoreCase = true) -> HidMatch.ADDRESS
            HidPolicy.nameLooksLikeRc003(device.name) -> HidMatch.NAME_ONLY
            else -> HidMatch.UNRELATED
        }
        val foreground = rootPackage() ?: lastForeground
        if (!foreground.isNullOrBlank()) {
            Hub.update { copy(foreground = "前台应用：$foreground") }
        }
        val watched = setOf(HubIsolation.UU) + Prefs.extraPackages(this)
        val button = RemoteButton.fromAndroidKey(event.keyCode)
        val fromThisRemote = match == HidMatch.EXACT || match == HidMatch.ADDRESS
        val confirm = if (fromThisRemote) {
            ConfirmEnter.event(event.keyCode, event.action == KeyEvent.ACTION_UP, event.repeatCount)
        } else {
            null
        }
        if (confirm != null) MappingBus.handler?.invoke(listOf(confirm))
        val forward = Hub.mappingEnabled &&
            button != null &&
            button != RemoteButton.OK &&
            button.forwards &&
            fromThisRemote &&
            event.repeatCount == 0
        if (forward) {
            val events = MappingStore.edge(button, event.action != KeyEvent.ACTION_UP)
            if (events.isNotEmpty()) MappingBus.handler?.invoke(events)
        }
        val consume = confirm != null || fromThisRemote && button == RemoteButton.OK || forward || HidPolicy.shouldConsume(
            match = match,
            keyCode = event.keyCode,
            foregroundPackages = setOfNotNull(foreground),
            voiceHoldActive = Hub.voiceHold.get(),
            watchedPackages = watched,
        )
        val edge = VoiceInput.talkEdge(
            keyCode = event.keyCode,
            keyUp = event.action == KeyEvent.ACTION_UP,
            repeatCount = event.repeatCount,
            fromRemote = match != HidMatch.UNRELATED,
            source = VoiceInput.source(Hub.atvvReady || Hub.shellReady, Prefs.tabletMicFallback(this)),
        )
        if (edge == TalkEdge.START) VoiceKeyBus.voiceKey(true)
        if (edge == TalkEdge.STOP) VoiceKeyBus.voiceKey(false)
        val action = if (event.action == KeyEvent.ACTION_UP) "松开" else "按下"
        Hub.update {
            copy(
                lastKey = "$action keyCode=${event.keyCode} 设备=${device?.name ?: "未知"} " +
                    "VID=${device?.vendorId ?: 0} PID=${device?.productId ?: 0} " +
                    "匹配=$match ${if (consume) "已吞掉" else "已放行"}",
            )
        }
        return consume
    }

    private fun bluetoothAddress(device: android.view.InputDevice): String? = try {
        val method = android.view.InputDevice::class.java.getMethod("getBluetoothAddress")
        method.invoke(device) as? String
    } catch (_: Exception) {
        null
    }

    private fun rootPackage(): String? =
        try {
            rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() && it != packageName }
        } catch (_: Exception) {
            null
        }

    override fun onDestroy() {
        Hub.update { copy(isolation = "无障碍服务已关闭。UU 在前台时，遥控器按键会重新进到 UU。") }
        super.onDestroy()
    }

    companion object {
        fun enabled(context: Context): Boolean {
            val expected = "${context.packageName}/${RemoteKeyIsolationService::class.java.name}"
            val flat = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            return flat.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
