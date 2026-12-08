# HID 隔离：策略与仍需实机确认的风险

网易 UU 远程（`com.netease.uuremote`）在平板前台全屏时，会把蓝牙键盘事件转发到正在被控的 Mac。小米蓝牙遥控器 2 Pro 的语音键在 HID 里表现为键盘 **F5**（`KeyEvent.KEYCODE_F5 = 135`）。如果这只 F5 进了 UU，Mac 上的焦点会收到 F5，和接收端要发给 Typeless 的右 Option（Right Option，`kVK_RightOption` / `0x3D`）互相干扰。Mac 0.1.16 不合成 Control+Option+Shift+F19，也不合成 Fn。

## 采用的做法

平板是无障碍服务 `RemoteKeyIsolationService`。

- 清单里声明 `canRequestFilterKeyEvents="true"`，并设置 `flagRequestFilterKeyEvents`。`onServiceConnected` 里再设一次同样的 flag，避免只写 XML 时系统不生效。
- `onKeyEvent` 返回 `true` 时，事件在到达前台窗口之前被丢掉。这是 Android 公开的按键过滤接口，不是另造一套输入注入。
- 只处理认得出的遥控器，不吞普通键盘：
  - VID `0x2717` 且 PID `0x32B8`，或
  - 运行时能读到的蓝牙地址与当前 GATT 连接一致（`InputDevice.getBluetoothAddress()` 不在 API 35 的公开 stub 里，所以用反射；读不到就当没有），或
  - 设备名像 RC003 / MIOM / 蓝牙语音遥控器。名字匹配**只吞 F5**，不吞方向键。
- UU 在前台，或 ATVV 语音键正处于按住状态时，VID/PID 或地址匹配的遥控器的**全部** HID 键都吞掉。语音键 F5 只要身份匹配就吞掉，避免它打进平板上的其他输入框再被 UU 转发。
- 前台包名来自 `TYPE_WINDOW_STATE_CHANGED` 和 `rootInActiveWindow.packageName`。只读包名，不读界面文字。界面会把最近的包名和按键记在内存里，方便实机对照。
- 若全屏画面的包名不是 `com.netease.uuremote`，把那个包名填进「额外要隔离的前台包名」。

监听本身在 `connectedDevice` 前台服务里，UU 盖住平板时 GATT 和局域网发送继续跑。主路径是遥控器麦克风，不申请 `RECORD_AUDIO`。

## 必须在真机上确认的事

云端环境没有这只遥控器和这块平板，下面几项代码不能代替实测。

1. HyperOS 是否真的把蓝牙 HID 先交给无障碍服务。若界面里「最近按键」一直是「还没有看到按键」，说明 `onKeyEvent` 没被调用，过滤没有生效。侧载应用在 Android 13+ 可能要先在应用信息里允许受限设置，服务才能打开。
2. UU 全屏时前台包名是不是 `com.netease.uuremote`。官方客户端的包名是这个；若沉浸画面换了进程，用界面上显示的包名补进额外列表。UU 带有自己的 `libinputmanager`，如果它在无障碍之前就吃掉了 KeyEvent，过滤会失败。这种情况要换方案，本切片没有做 Shizuku 或输入法接管。
3. 语音键是不是只有 F5。若日志里的 keyCode 不是 135，以日志为准再收紧策略。
4. VID/PID 在 HyperOS 的蓝牙 HID 上是否是 `2717/32B8`。如果是 0/0，就只能靠名字吞 F5，方向键仍可能进 UU。
5. 按住语音键时的连发（repeat）是否都被吞掉，Mac 上不应出现一串 F5。
6. 无障碍关闭时，本程序会明确写「UU 仍会收到按键」，不会假装已经隔离。

无障碍服务不是系统「无障碍工具」标记（`isAccessibilityTool` 保持默认）。若 HyperOS 因此拒绝过滤按键，下一步才是打开该标记并重新实测；当前不把它伪装成读屏工具。
