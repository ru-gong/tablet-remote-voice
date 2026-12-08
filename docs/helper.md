# ATVV helper（脱离 adb 会话）

现场拾音跑在平板的 uid 2000（shell）里，类名：

```
dev.rugong.tabletremotevoice.shell.AtvvShellMain
```

`app_process` 不会走 `ActivityThread.main()`。helper 必须在碰到 `BluetoothAdapter` 之前自己装上 `BluetoothServiceManager`。就绪日志里应能看到 uid 2000，而不是停在「蓝牙未打开」。

这个类在本树的 `app/` **0.1.11**（`versionCode` 12）里，会打进 debug APK。脚本通过 `pm path dev.rugong.tabletremotevoice` 找到已安装的那个包。先安装本树编出来的 APK，再跑启动脚本。

## 启动

在连着平板的电脑上：

```sh
# 可选：第一参数是 adb 序列号。不写则用 adb 的默认设备。
sh scripts/start-atvv-shell.sh
sh scripts/start-atvv-shell.sh <serial>
```

脚本会：

1. `adb push` `scripts/atvv-shell-loop.sh` 到 `/data/local/tmp/atvv-shell-loop.sh`
2. 若设备上已经有 `AtvvShellMain`，打印 `already-running` 并退出
3. 否则 `setsid /system/bin/sh /data/local/tmp/atvv-shell-loop.sh`，标准输入接到 `/dev/null`，日志接到 `/data/local/tmp/atvv-shell.log`

`setsid` 让新会话在 adb shell 退出后继续活着。循环脚本本身 `trap '' HUP`，忽略挂断。把 pid 写到 `/data/local/tmp/atvv-shell.pid`。

循环每次：

```sh
APK=$(pm path dev.rugong.tabletremotevoice | sed 's/^package://' | tr -d '\r')
app_process -Djava.class.path="$APK" /system/bin dev.rugong.tabletremotevoice.shell.AtvvShellMain
```

进程退出后等 1 秒再拉起。包还没装时每 2 秒重试。

不要改成下面这种写法。在目标平板上，`CLASSPATH` 环境变量进不了这个 `app_process`，类找不到，进程会以 134 退出：

```sh
# 不要这样启动
CLASSPATH=$(pm path dev.rugong.tabletremotevoice | sed 's/^package://' | tr '\n' ':')
exec app_process /system/bin dev.rugong.tabletremotevoice.shell.AtvvShellMain
```

## 和 USB、重启的关系

- 启动成功之后可以拔掉 USB。监督循环不依赖这根线。
- 拔线后再连上，`adb shell kill -0 $(cat /data/local/tmp/atvv-shell.pid)` 仍应成功（pid 文件在的时候）。
- **平板一重启，setsid 出去的进程就没了。** 循环不会自己越过重启。再插上 USB，把 `scripts/start-atvv-shell.sh` 跑一次。
- 同一时间只留一个 helper。

## 应用侧

先解锁平板，打开「平板遥控语音」，不要改已经填好的中继主机、端口、令牌和指纹，再点「开始监听」。应用应在 `127.0.0.1:14764` 上接受 helper。只绑定 loopback，不要绑定 `0.0.0.0`。

日志里出现连上 `127.0.0.1:14764`（或 `HELPER_READY` / 「Shell 助手已连上」）之后，再按住遥控器右上角语音键。在这之前按键，helper 还没把音频交给应用。

`VoiceCaptureService` 在清单里 `exported="false"`。不要用 `am startservice` 去拉它。

Helper 不读中继设置。令牌只在平板应用里。

## 这条链路上 helper 要做的协议事

按住语音键时，这只遥控器不一定先发 `0x08` search start。推流以控制通知 `0x04`（AUDIO_START）为开始。helper 要把 `0x04` 当成有效开始，并按需写 `MIC_OPEN`（`0x0C`）；在 `0x00` / AUDIO_STOP 时写 `MIC_CLOSE`。只等 `0x08` 会得到空窗口。

音频帧交给应用之后，应用再经 TLS 中继发给 Mac。Mac 的行为见 [runtime.zh.md](runtime.zh.md)。
