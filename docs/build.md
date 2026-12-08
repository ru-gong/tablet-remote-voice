# 构建

## 工具

| 目标 | 工具 |
| --- | --- |
| `protocol`、`relay` | JDK 17 或 21，仓库里的 Gradle wrapper **8.11.1** |
| `app` | 同上，外加 Android SDK，`compileSdk` 35 |
| `mac` | macOS 12+，Swift 5.10 或更新。Swift Package Manager，不需要单独的 Xcode 工程文件 |

`./gradlew` 与 `gradle/wrapper/gradle-wrapper.jar` 是上游 Gradle 的 wrapper（Apache-2.0），版本由 `gradle/wrapper/gradle-wrapper.properties` 固定到 `gradle-8.11.1-bin.zip`。第一次运行会下载该发行包。

Android SDK 路径不要提交。`local.properties` 已在 `.gitignore` 里。可以：

```sh
export ANDROID_HOME="$HOME/Android/Sdk"
```

`scripts/test.sh` 在发现 `ANDROID_HOME` 且还没有 `local.properties` 时，会在本地写出 `sdk.dir`。那个文件留在本机。

## 协议与中继

不需要令牌，也不需要 Android SDK：

```sh
./gradlew :protocol:test :relay:test
```

中继测试会用 JDK 的 `keytool` 生成临时库，密码只存在于测试进程里。

## 平板

```sh
./gradlew :app:assembleDebug
```

产物在 `app/build/outputs/apk/debug/`。`*.apk` 被 git 忽略。包名 `dev.rugong.tabletremotevoice`，`versionName` **0.1.11**，`versionCode` **12**。

这个 APK 含有 `dev.rugong.tabletremotevoice.shell.AtvvShellMain`。安装后用 [helper.md](helper.md) 里的 `scripts/start-atvv-shell.sh` 做 uid 2000 拾音。

## Mac

在 Mac 上，从仓库根目录：

```sh
sh scripts/build-mac-app.sh
```

脚本在 `mac/` 里执行 `swift build -c release`，再拼一个本地的「平板遥控语音接收端.app」。它不安装驱动，也不改系统默认输入或输出。`.app` 与 `mac/.build/` 不要提交。

测试：

```sh
cd mac && swift test
```

`Package.swift` 在 macOS 上同时编 `TabletVoiceCore` 和可执行文件 `TabletVoiceReceiver`。非 macOS 上只暴露 core 库，编不出接收端界面。`Info.plist` 里的短版本是 **0.1.16**，构建号 **8**。

接收端需要辅助功能权限才能发右 Option 和回车。虚拟麦使用已经安装的 OpenRemoteAudio。不要把该设备设成系统默认设备。

## 一次性检查

```sh
sh scripts/test.sh
```

有 Android SDK 时会多编一次 debug APK。PATH 里有 `swift` 时会跑 `swift test`（接收端测试需要 macOS）。
