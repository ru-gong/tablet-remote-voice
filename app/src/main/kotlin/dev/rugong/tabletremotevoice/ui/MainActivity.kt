// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import dev.rugong.tabletremotevoice.Hub
import dev.rugong.tabletremotevoice.MappingStore
import dev.rugong.tabletremotevoice.Prefs
import dev.rugong.tabletremotevoice.VoiceKeyBus
import dev.rugong.tabletremotevoice.protocol.RelayCodec
import dev.rugong.tabletremotevoice.protocol.TalkEdge
import dev.rugong.tabletremotevoice.protocol.VoiceInput
import dev.rugong.tabletremotevoice.capture.VoiceCaptureService
import dev.rugong.tabletremotevoice.isolation.RemoteKeyIsolationService

class MainActivity : ComponentActivity() {
    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            Prefs.setTabletMicFallback(this, true)
            Hub.atvvReady = false
            Hub.log("已改用平板麦克风。按住遥控器语音键说话。UU 在前台时请先打开无障碍服务。")
        } else {
            Hub.log("没有麦克风权限，无法改用平板麦克风。遥控器麦克风仍然被系统禁止。")
        }
    }

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        val missing = granted.filterValues { !it }.keys
        if (missing.isEmpty()) {
            Hub.log("蓝牙和通知权限已授予。")
        } else {
            Hub.log("还缺权限：${missing.joinToString { it.substringAfterLast('.') }}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val relay = Prefs.relaySettings(this)
        MappingStore.load(this)
        Hub.update {
            copy(
                diagnostic = Prefs.diagnostic(this@MainActivity),
                relay = relay.describe(),
                tabletMicFallback = Prefs.tabletMicFallback(this@MainActivity),
            )
        }
        setContent {
            HomeScreen(
                initialExtraPackages = Prefs.extraPackagesText(this),
                uuInstalled = uuInstalled(),
                onRequestPermissions = { requestNeededPermissions() },
                onOpenAccessibility = {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                },
                onOpenBattery = {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                },
                onDiagnostic = { Prefs.setDiagnostic(this, it) },
                onExtraPackages = { Prefs.setExtraPackages(this, it) },
                initialRelayHost = relay.host,
                initialRelayPort = relay.port.takeIf { it > 0 }?.toString() ?: RelayCodec.DEFAULT_PORT.toString(),
                initialRelayToken = relay.token,
                initialRelayPin = relay.certSha256,
                onRelay = { host, port, token, pin -> Prefs.setRelay(this, host, port, token, pin) },
                onUseTabletMic = {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED
                    ) {
                        Prefs.setTabletMicFallback(this, true)
                        Hub.log("已改用平板麦克风。按住遥控器语音键说话。UU 在前台时请先打开无障碍服务。")
                    } else {
                        micPermission.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                onStart = {
                    if (!hasBluetooth()) {
                        requestNeededPermissions()
                        Hub.log("请先允许蓝牙连接，再开始监听。")
                    } else {
                        VoiceCaptureService.start(this)
                    }
                },
                onStartAddress = { VoiceCaptureService.start(this, it) },
                onStop = { VoiceCaptureService.stop(this) },
            )
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (Hub.state.value.capturingShortcut && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val device = event.device
            val remote = device != null && (
                device.vendorId == dev.rugong.tabletremotevoice.protocol.Rc003Profile.VENDOR_ID ||
                    dev.rugong.tabletremotevoice.protocol.HidPolicy.nameLooksLikeRc003(device.name)
                )
            if (!remote) {
                MappingStore.capture(
                    this,
                    event.keyCode,
                    event.isCtrlPressed,
                    event.isAltPressed,
                    event.isShiftPressed,
                    event.isMetaPressed,
                )
                return true
            }
        }
        val edge = VoiceInput.talkEdge(
            keyCode = event.keyCode,
            keyUp = event.action == KeyEvent.ACTION_UP,
            repeatCount = event.repeatCount,
            fromRemote = true,
            source = VoiceInput.source(Hub.atvvReady || Hub.shellReady, Prefs.tabletMicFallback(this)),
        )
        if (edge != null) {
            VoiceKeyBus.voiceKey(edge == TalkEdge.START)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        val enabled = RemoteKeyIsolationService.enabled(this)
        if (!enabled) {
            Hub.update {
                copy(isolation = "无障碍服务未开启。请到系统设置里打开「平板遥控语音」，否则 UU 远程仍会收到遥控器按键。")
            }
        }
    }

    private fun requestNeededPermissions() {
        val needed = buildList {
            if (!hasBluetooth()) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isEmpty()) Hub.log("蓝牙和通知权限已经有了。")
        else permissions.launch(needed.toTypedArray())
    }

    private fun hasBluetooth(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private fun uuInstalled(): Boolean = try {
        packageManager.getPackageInfo("com.netease.uuremote", 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}
