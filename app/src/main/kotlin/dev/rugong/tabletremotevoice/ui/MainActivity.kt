// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import dev.rugong.tabletremotevoice.Hub
import dev.rugong.tabletremotevoice.Prefs
import dev.rugong.tabletremotevoice.protocol.RelayCodec
import dev.rugong.tabletremotevoice.capture.VoiceCaptureService
import dev.rugong.tabletremotevoice.isolation.RemoteKeyIsolationService

class MainActivity : ComponentActivity() {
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
        Hub.update {
            copy(diagnostic = Prefs.diagnostic(this@MainActivity), relay = relay.describe())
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
