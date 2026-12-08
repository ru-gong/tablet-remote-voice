# 运行逻辑

人在平板前，用网易 UU（`com.netease.uuremote`）远程一台 Mac。声音不从平板自带麦克风来，也不把遥控器改配到 Mac。拾音在平板上完成，桌面只接收已经解码的 PCM 和少量控制帧。

## 设备与通道

小米蓝牙遥控器 2 Pro（型号 RC003-MS）同时有两条蓝牙通道：

| 通道 | 作用 |
| --- | --- |
| BLE GATT / Google ATVV | 遥控器麦克风。16 kHz、120 字节 IMA/DVI ADPCM 帧 |
| 蓝牙 HID 键盘 | 实体键。语音键在 Android 上是 `KEYCODE_F5`（135） |

ATVV 服务、写特征、音频通知和控制通知的常量在 `protocol` 的 `Atvv` 里，Mac 侧不直接连这只遥控器。

在 Android 13+ / HyperOS 上，普通第三方应用没有 `BLUETOOTH_PRIVILEGED`，订不了 ATVV 通知。AOSP shell（uid 2000）在目标平板上有这份权限。因此现场拾音留在 uid 2000 的 helper 里，不在普通应用进程里订 GATT。

## 两条键路

```
确认键
  遥控器 HID → 平板应用
            → TLS 中继（不透明转发）
            → Mac 收到按键帧（流类型 8，键盘码 36）
            → CGEvent 发出 Return（vk 36）

语音键
  遥控器 ATVV → helper（AtvvShellMain，uid 2000）
             → 回环 TCP 127.0.0.1:14764（只绑 loopback）
             → 平板应用
             → TLS 中继
             → Mac：右 Option 点按，打开 Typeless
             → PCM 写入已存在的虚拟麦「遥控器麦克风」
             → Typeless 把文字贴进当前焦点输入框
             → 松开后再点一次右 Option，结束
```

### 确认键 → 回车

Mac 0.1.16 把「键盘、按下或松开、码为 36」的按键帧交给 `KeyInjector.postReturn`。36 是 macOS 的 Return，不是数字键盘回车，也不是通用键位映射。没有辅助功能权限时不发键，并在界面说明。

平板快照 0.1.0 的 Kotlin 协议还没有流类型 8，所以这份源码编出来的应用不会发出确认键帧。接收端已经按这个帧实现。中继不解析该类型，原样转发应用数据。

### 语音键 → 右 Option + 虚拟麦

Helper 把 ATVV 音频交给平板应用。应用沿已接通的中继（或同一地点的局域网捷径）发送开始、PCM、结束。

Mac 在收到开始、虚拟麦已就绪、且进程有辅助功能权限时：

1. 先强制松开右 Option，避免上一轮卡住
2. 按下右 Option（`kVK_RightOption` = `0x3D`，标志含 `NX_DEVICERALTKEYMASK` = `0x40`），作为 Typeless 的开始
3. 按界面上的 cue 等待（默认 450 ms）放预卷，再把 16 kHz PCM 重采样写入虚拟麦
4. 收到结束后，排掉一段静音尾巴（默认 250 ms），再松开/再点右 Option，作为 Typeless 的停止

不合成 Control、Shift、F19 或 Fn。`KeyInjector` 若看到 `function == true` 会拒绝并松开右 Option。注入失败时同样强制松开右 Option。

Typeless 自己监听右 Option。它从虚拟输入「遥控器麦克风」识别，再把文字贴进 UU 远程画面里当前的 Mac 焦点。本程序不做语音识别，也不把音频写成文件。

虚拟设备沿用已经安装的 OpenRemoteAudio：

| 角色 | 名字 | UID |
| --- | --- | --- |
| Typeless 选用的输入 | 遥控器麦克风 | `OpenRemoteAudio_UID` |
| 接收端写入的隐藏输出 | 遥控器麦克风（内部输出） | `OpenRemoteAudio_2_UID` |

接收端只往这只隐藏输出写。它不把该设备设成系统默认输入或默认输出。若系统设置里已经指到它，界面会提示你自己改回去，并只在 Typeless 里选这只麦。不要为这条链路安装 BlackHole。

## 中继

平板和 Mac 都是客户端，主动连出。中继不需要平板或 Mac 开入站端口，也不要再套一层必须先拨通的 VPN。

- 只接受 TLS。没有明文端口。
- 主机、端口由操作者填写。服务器用 `RELAY_HOST`（默认监听地址在代码里是 `0.0.0.0`）和 `RELAY_PORT`（未设置时用代码默认 **47631**）。客户端在界面里填同一台主机、同一个端口。
- 共享令牌：服务器 `export RELAY_TOKEN=…`；客户端在界面填写。第一帧必须是令牌。令牌不对的连接会被拒绝，音频不会交给另一端。
- 证书若不是系统信任的，把进程打印的 SHA-256 填进两端的指纹栏。不要把指纹提交进仓库。
- 同一令牌下一只平板、一台 Mac。音频只留在内存里的套接字缓冲。

公司网和家里网可能使用同一段局域网地址。不要靠记住的局域网地址跨站点重拨。跨站点、蜂窝、或地址会冲突时走中继。同一地点、当前链路、并且网关 MAC 一致时，应用仍可以把组播发现当作少一跳的捷径。

### Mac 侧重连

`RelayLink`（0.1.16）：

- TCP keepalive：空闲 15 秒，间隔 5 秒，次数 3
- 没有在途发送时，大约每 10 秒发一帧应用层 ping，避免连接被中间设备静默丢掉
- 每次发送记下开始时间。若最老的一次发送超过 **12 秒** 还没完成，或发送回调报错，界面写「中继没有响应，正在重连。」然后换一条连接
- 重连按连接代号排队。被换掉的那条连接上的回调不能再取消新连接

## Helper 与平板重启

见 [helper.md](helper.md)。要点：

- 用 `scripts/start-atvv-shell.sh` 经 adb 把监督脚本推到平板，并以 `setsid` 启动，这样 adb 会话结束不会杀掉它
- 设备上的循环忽略 SIGHUP；`app_process` 退出后约 1 秒再拉起
- 启动类：`app_process -Djava.class.path="$APK" /system/bin dev.rugong.tabletremotevoice.shell.AtvvShellMain`
- 不要用 `CLASSPATH` 环境变量那种写法，这台平板上会找不到类
- 只绑 `127.0.0.1:14764`，不要绑 `0.0.0.0`
- 先在平板上打开应用并点「开始监听」，再期待日志里出现已连上 `127.0.0.1:14764`
- `VoiceCaptureService` 未导出，不要用 `am` 去启动它
- 监督循环不要求 USB 一直插着。平板重启后进程都没了，需要再插 USB，把启动脚本跑一次

## 本树实际编出来的平板

`app/` 是 0.1.0：

- `VoiceCaptureService` 在应用进程里创建 `AtvvSession`，自己做 GATT
- 语音键按下后发送流的开始 / 音频 / 结束（类型 3 / 4 / 5），Mac 0.1.16 会把开始和结束当成 Typeless 的右 Option 会话
- 没有 helper 类，没有 14764，没有确认键帧

在目标 HyperOS 上，应用进程里的 GATT 订阅并不是已经核对过的路径。核对过的拾音路径是 uid 2000 的 helper。本树把 helper 的启动脚本和 Mac 0.1.16 一起放进来，是为了让运行说明和现场脚本有落点；它不能把 0.1.0 的 APK 变成那个 helper。

## HID

UU 全屏时会把蓝牙键盘转发到 Mac。语音键的 F5 若漏过去，会和右 Option 抢焦点。平板用无障碍服务 `RemoteKeyIsolationService` 在事件到达前台窗口之前丢掉认得出的遥控器按键。策略与尚未在每台机器上确认的风险见 [hid-isolation.md](hid-isolation.md)。无障碍没打开时，不要假装 F5 已经被吃掉。
