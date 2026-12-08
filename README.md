# 平板遥控语音 / Tablet Remote Voice

Android 平板在网易 UU 远程一台 Mac 时，用小米蓝牙遥控器 2 Pro（RC003-MS）拾音，经应用层 TLS 中继把声音送到 Mac 上已经存在的虚拟麦克风，并让 Typeless 把识别文字打进当前焦点输入框。

While 网易 UU remotes a Mac, the Android tablet and a Xiaomi Bluetooth Remote 2 Pro (RC003-MS) capture voice. An application-layer TLS relay carries it to a Mac receiver, which writes a persistent virtual microphone and toggles Typeless so the recognized text lands in the focused field.

许可证 / License: **GPL-3.0-only**（见 `LICENSE` 与 `COPYRIGHT`）。没有 “or later”。本仓库不包含、也不嵌套 [OpenRemoteAssistant](https://github.com/ru-gong/OpenRemoteAssistant) 的源码或安装包。

## 本树里的版本

| 部分 | 标签 | 说明 |
| --- | --- | --- |
| Android 平板应用 `app/` | **0.1.11**（`versionCode` 12） | 包名 `dev.rugong.tabletremotevoice`。含 `shell/AtvvShellMain` 与 `127.0.0.1:14764` |
| Mac 接收端 `mac/` | **0.1.16**（`CFBundleVersion` 8） | 显示名「平板遥控语音接收端」。右 Option 基线，未随平板源码改动 |
| TLS 中继 `relay/` | 无独立 versionName | 只开 TLS。代码里的默认端口是 **47631** |
| 共享协议 `protocol/` | 与平板 0.1.11、中继一起编译 | Kotlin 含流类型 8（确认键 → vk 36）、`ShellLink` `127.0.0.1:14764`、写阻塞 12 秒。Mac 仍用自己的 Swift 编解码发右 Option |

Mac 0.1.16 核对过的行为：

- 确认键帧 → 发出回车（macOS virtual key **36**，Return）
- 中继写阻塞约 **12 秒** 则重连，并开 TCP keepalive 与应用层 ping。状态文案是「中继没有响应，正在重连。」
- Typeless 热键只是 **右 Option**（`kVK_RightOption` / `0x3D`，带 `NX_DEVICERALTKEYMASK`）。不是 Control+Option+Shift+F19，也不是 Fn

## 目录

```
app/          Android 平板（Gradle application 模块）
mac/          Mac 接收端 0.1.16（Swift Package Manager）
relay/        TLS 中继（Gradle JVM）
protocol/     平板与中继共用的协议 / 编解码
scripts/      脱离终端的 ATVV helper、中继、Mac 打包、测试
docs/         运行、构建、helper、中继、HID 隔离
gradle/       Gradle 8.11.1 wrapper
LICENSE       GPL-3.0 全文
COPYRIGHT     GPL-3.0-only 归属说明
```

`mac/` 与快照里的 Mac 目录是同一套 SwiftPM 布局，因此直接换成 0.1.16，没有再拆一层 `mac-receiver/`。

## 端到端怎么跑

完整说明：

- 中文：[docs/runtime.zh.md](docs/runtime.zh.md)
- English: [docs/runtime.en.md](docs/runtime.en.md)

现场两条路：

1. **确认键。** 平板把确认键送给应用，应用经 TLS 中继交给 Mac。Mac 对焦点发出 Return（vk 36）。
2. **语音键。** 官方 helper `AtvvShellMain` 以 `app_process` 跑在 uid 2000，通过 ATVV GATT 从 RC003-MS 收 16 kHz ADPCM，解码后经回环 `127.0.0.1:14764` 交给平板应用，再经中继到 Mac。Mac 注入右 Option 来开关 Typeless，把 PCM 写入已经存在的虚拟麦（OpenRemoteAudio / 「遥控器麦克风」）。Typeless 把文字贴进当前输入框。

平板和 Mac **都主动拨出**到同一台 TLS 中继。主机和端口在环境变量或界面里填（`RELAY_HOST`、`RELAY_PORT`）。令牌来自环境变量或界面。

Helper 用 `scripts/start-atvv-shell.sh` 启动：`setsid`、忽略 SIGHUP、设备上的监督循环。拔掉 USB 之后循环还在。**平板重启之后，循环没了，需要再用 USB 跑一次启动脚本。** 详见 [docs/helper.md](docs/helper.md)。

本程序不修改系统默认输入或输出设备。不要为了这条链路去安装 BlackHole；代码里若看到该名字，只表示机器上已经有这只设备时的后备，不是安装步骤。

### 平板 0.1.11 和 helper

`app/` 是 **0.1.11**（`versionCode` 12）。`./gradlew :app:assembleDebug` 打出的包里就有 `dev.rugong.tabletremotevoice.shell.AtvvShellMain`。`scripts/start-atvv-shell.sh` 和 `scripts/atvv-shell-loop.sh` 启动的就是这个类。

- 点「开始监听」后，`ShellAudioBridge` 只在 `127.0.0.1:14764` 上听。应用进程不再自己去订 ATVV，避免和 uid 2000 的助手抢同一条 GATT。
- 确认键由 `ConfirmEnter` 编成流类型 8、macOS virtual key 36。中继原样转发。Mac 0.1.16 发出 Return。
- 平板 `RelayClient` 与 Mac 一样：写阻塞约 12 秒就重连，状态文案是「中继没有响应，正在重连。」
- `protocol` 里的 `TypelessChord` 仍描述 Control+Option+Shift+F19。Mac 0.1.16 **不使用**这组和弦，语音开始和结束由接收端自己点右 Option。

## 构建

需要 JDK 17（本树用 Gradle 8.11.1；Android Gradle Plugin 8.7.3 在 JDK 21 上也可以配置）。Android SDK 只在编平板时需要。Mac 接收端在 macOS 上用 Swift 5.10+ 构建。

```sh
# 协议与中继测试（不需要 Android SDK，也不需要令牌）
./gradlew :protocol:test :relay:test

# 平板 debug APK（需要 ANDROID_HOME 或 local.properties 里的 sdk.dir）
./gradlew :app:assembleDebug

# 本机 TLS 中继。令牌只用环境变量，脚本里没有默认值。
export RELAY_TOKEN='…'
sh scripts/run-relay.sh

# Mac 上：
sh scripts/build-mac-app.sh
cd mac && swift test
```

细节见 [docs/build.md](docs/build.md)、[docs/relay.md](docs/relay.md)、[docs/deploy.md](docs/deploy.md)。`gradlew` 是上游 Gradle wrapper（Apache-2.0），只用来构建。

## 安全

- **不要**把中继令牌、PIN、keystore 密码或证书私钥提交进 git，也不要写进文档。
- 服务器：`export RELAY_TOKEN=…`，生产环境再设 `RELAY_KEYSTORE` 与 `RELAY_KEYSTORE_PASSWORD`。仓库里没有可用的默认令牌。
- 平板和 Mac 的令牌只留在本机界面或本机偏好里。指纹在中继进程启动时打印，填到两端的指纹栏；不要把某一次部署的指纹写进仓库。
- 主机与端口用 `RELAY_HOST` / `RELAY_PORT`（以及客户端界面）填写。文档不指定某台现网机器。
- `.gitignore` 排除令牌文件、`.env`、keystore、`local.properties`、日志和 APK。发布二进制若确有需要，只放在 `releases/`，并尽量不要把巨大的 APK 放进 git。

## English

This is a GPL-3.0-only monorepo. The checked-in Mac receiver is **0.1.16** (build 8): Confirm frames become Return (virtual key 36); a relay write that stalls for about 12 seconds reconnects, with TCP keepalive, an application ping, and the status 「中继没有响应，正在重连。」; Typeless is toggled with **Right Option only**.

The checked-in Android app is **0.1.11** (`versionCode` 12, `dev.rugong.tabletremotevoice`). It includes `AtvvShellMain`, a loopback listener on `127.0.0.1:14764`, confirm-key frames (stream type 8, virtual key 36), and the same 12-second relay write-stall reconnect. The helper scripts in `scripts/` are the detached uid-2000 supervisor (`setsid`, ignore `SIGHUP`, restart loop) for that class inside the APK this tree builds. After the tablet reboots, run `scripts/start-atvv-shell.sh` once over USB.

Both clients dial out to a TLS relay. Set the host, port, and token locally. Never commit a real token. Do not change the system default audio devices, and do not install BlackHole for this path. See `docs/runtime.en.md`.
