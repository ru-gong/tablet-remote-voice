// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.rugong.tabletremotevoice.Hub
import dev.rugong.tabletremotevoice.MappingStore
import dev.rugong.tabletremotevoice.protocol.KeyPreset
import dev.rugong.tabletremotevoice.protocol.RemoteButton

private val Ink = Color(0xFF121410)
private val Card = Color(0xFF1C2118)
private val Paper = Color(0xFFF3F1E7)
private val Muted = Color(0xFFA8A89A)
private val Amber = Color(0xFFE2A54A)
private val Moss = Color(0xFF7D9A62)

@Composable
fun HomeScreen(
    initialExtraPackages: String,
    uuInstalled: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenBattery: () -> Unit,
    onDiagnostic: (Boolean) -> Unit,
    onExtraPackages: (String) -> Unit,
    initialRelayHost: String,
    initialRelayPort: String,
    initialRelayToken: String,
    initialRelayPin: String,
    onRelay: (String, String, String, String) -> Unit,
    onUseTabletMic: () -> Unit,
    onStart: () -> Unit,
    onStartAddress: (String) -> Unit,
    onStop: () -> Unit,
) {
    val state by Hub.state.collectAsState()
    var extra by rememberSaveable { mutableStateOf(initialExtraPackages) }
    var relayHost by rememberSaveable { mutableStateOf(initialRelayHost) }
    var relayPort by rememberSaveable { mutableStateOf(initialRelayPort) }
    var relayToken by rememberSaveable { mutableStateOf(initialRelayToken) }
    var relayPin by rememberSaveable { mutableStateOf(initialRelayPin) }
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = Ink,
            surface = Card,
            primary = Amber,
            onPrimary = Color(0xFF1A1408),
            onBackground = Paper,
            onSurface = Paper,
            secondary = Moss,
        ),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = Ink) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("平板遥控语音", style = MaterialTheme.typography.headlineMedium, color = Paper)
                Text(
                    "小米蓝牙遥控器 2 Pro 的麦克风，经同一张局域网，送到 Mac 上的虚拟麦克风，并替 Typeless 按下开始和结束。平板自带麦克风不参与。",
                    color = Muted,
                    fontSize = 15.sp,
                )
                Section("遥控器") {
                    Text(state.identity, color = Paper)
                    Text(state.status, color = Muted)
                }
                Section("权限") {
                    Text(
                        if (uuInstalled) "已安装网易 UU 远程（com.netease.uuremote）。" else "这台平板上还没看到 UU 远程。",
                        color = Paper,
                    )
                    Text(state.isolation, color = Muted)
                    Text(state.foreground, color = Paper)
                    Text(state.lastKey, color = Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onRequestPermissions) { Text("蓝牙和通知") }
                        OutlinedButton(onClick = onOpenAccessibility) { Text("无障碍") }
                    }
                    OutlinedButton(onClick = onOpenBattery) { Text("电池优化") }
                    Text(
                        "HyperOS 上还需要在应用信息里允许后台运行。无障碍服务只看前台包名，不读屏幕内容。",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                }
                Section("深圳中继") {
                    Text(state.relay, color = Paper)
                    OutlinedTextField(
                        value = relayHost,
                        onValueChange = {
                            relayHost = it
                            onRelay(it, relayPort, relayToken, relayPin)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("主机，例如 47.107.156.105") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = relayPort,
                        onValueChange = {
                            relayPort = it.filter { ch -> ch.isDigit() }.take(5)
                            onRelay(relayHost, relayPort, relayToken, relayPin)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("端口，默认 47631") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = relayToken,
                        onValueChange = {
                            relayToken = it
                            onRelay(relayHost, relayPort, it, relayPin)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("共享令牌") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = relayPin,
                        onValueChange = {
                            relayPin = it
                            onRelay(relayHost, relayPort, relayToken, it)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("证书指纹，可空") },
                        singleLine = true,
                    )
                    Text(
                        "平板和 Mac 都主动连出。蜂窝和 VPN 只用中继。令牌只留在这台设备上。",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                }
                Section("局域网") {
                    Text(state.lan, color = Paper)
                    Text(
                        "同一地点、网关 MAC 一致时可以走局域网，少一跳。不会拨打记住的 192.168.0.x。",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                }
                if (state.shellReady) {
                    Section("遥控器麦克风") {
                        Text("Shell 助手已连上。按住遥控器右上角语音键，声音从遥控器麦克风送出。", color = Paper)
                    }
                } else if (state.running || state.atvvBlocked) {
                    Section("遥控器麦克风") {
                        Text(
                            "普通应用订不上 AB5E0001。先点「开始监听」，再在电脑上运行 scripts/start-atvv-shell.sh。助手连上后这里会变成「已连上」。",
                            color = Paper,
                        )
                        if (state.tabletMicFallback) {
                            Text(
                                "语音键现在改用平板麦克风。UU 全屏时请打开上面的无障碍服务，否则收不到这个键。",
                                color = Muted,
                            )
                        } else {
                            Button(
                                onClick = onUseTabletMic,
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = Color(0xFF1A1408)),
                            ) { Text("改用平板麦克风") }
                        }
                    }
                }
                MappingSection(state)
                Section("未验证固件") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("A.7.0.7 诊断", modifier = Modifier.weight(1f), color = Paper)
                        Switch(checked = state.diagnostic, onCheckedChange = onDiagnostic)
                    }
                    Text(
                        "默认关闭。A.7.0.7 是 OpenRemoteAssistant 0.2.10 拒绝的版本。打开后可以试听，但界面会一直标明未验证。",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                }
                OutlinedTextField(
                    value = extra,
                    onValueChange = {
                        extra = it
                        onExtraPackages(it)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("额外要隔离的前台包名") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    singleLine = true,
                )
                state.choices.forEach { choice ->
                    OutlinedButton(
                        onClick = { onStartAddress(choice.address) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("${choice.name}  ${choice.address}")
                    }
                }
                Button(
                    onClick = if (state.running) onStop else onStart,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = Color(0xFF1A1408)),
                ) {
                    Text(if (state.running) "停止监听" else "开始监听")
                }
                if (state.log.isNotEmpty()) {
                    Text("最近", color = Muted, fontSize = 13.sp)
                    state.log.forEach { line ->
                        Text(line, color = Paper, fontSize = 13.sp)
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun MappingSection(state: Hub.State) {
    val context = LocalContext.current
    var schemeName by rememberSaveable { mutableStateOf("") }
    var schemeText by rememberSaveable { mutableStateOf("") }
    Section("遥控器按键映射") {
        Text(state.bindingLine, color = Paper)
        Text(
            "先选遥控器上的一个键，再选 Mac 上的目标。启用后这些键不会作用在平板上，会送到正在远程的电脑。右上角语音键仍然只听写。",
            color = Muted,
            fontSize = 13.sp,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (state.mappingEnabled) "映射已启用" else "映射未启用", modifier = Modifier.weight(1f), color = Paper)
            Switch(checked = state.mappingEnabled, onCheckedChange = { MappingStore.setEnabled(context, it) })
        }
        listOf(
            listOf(RemoteButton.POWER, RemoteButton.MICROPHONE),
            listOf(RemoteButton.UP),
            listOf(RemoteButton.LEFT, RemoteButton.OK, RemoteButton.RIGHT),
            listOf(RemoteButton.DOWN),
            listOf(RemoteButton.BACK, RemoteButton.HOME, RemoteButton.MENU),
            listOf(RemoteButton.VOLUME_DOWN, RemoteButton.VOLUME_UP, RemoteButton.TV),
        ).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { button ->
                    val selected = state.selectedButton == button.id
                    OutlinedButton(onClick = { MappingStore.select(button) }) {
                        Text(if (selected) "【${button.title}】" else button.title)
                    }
                }
            }
        }
        Text("当前方案：${state.activeScheme}", color = Paper)
        state.schemeNames.forEach { name ->
            OutlinedButton(onClick = { MappingStore.useScheme(context, name) }, modifier = Modifier.fillMaxWidth()) {
                Text(if (name == state.activeScheme) "正在使用 · $name" else name)
            }
        }
        OutlinedTextField(
            value = schemeName,
            onValueChange = { schemeName = it.take(32) },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("新方案名称") },
            singleLine = true,
        )
        Button(onClick = { MappingStore.saveScheme(context, schemeName) }, modifier = Modifier.fillMaxWidth()) {
            Text("把当前映射存成方案")
        }
        KeyPreset.all.forEach { preset ->
            OutlinedButton(onClick = { MappingStore.setPreset(context, preset.id) }, modifier = Modifier.fillMaxWidth()) {
                Text(preset.title)
            }
        }
        Button(onClick = { MappingStore.setCapturing(true) }, modifier = Modifier.fillMaxWidth()) {
            Text(if (state.capturingShortcut) "正在录入，请按一个键" else "键盘录入")
        }
        OutlinedTextField(
            value = schemeText,
            onValueChange = { schemeText = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("方案文本，可复制或粘贴") },
            minLines = 3,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { schemeText = MappingStore.exportText(context) }) { Text("导出") }
            OutlinedButton(onClick = { MappingStore.importText(context, schemeText) }) { Text("导入") }
        }
    }
}

@Composable
private fun Section(title: String, body: @Composable () -> Unit) {
    Surface(color = Card, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, color = Amber, fontSize = 13.sp)
            body()
        }
    }
}
