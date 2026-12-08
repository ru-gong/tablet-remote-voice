# Runtime

The person is at an Android tablet. 网易 UU (`com.netease.uuremote`) is remoting a Mac. Audio does not come from the tablet microphone, and the remote is not paired to the Mac. The tablet captures; the Mac receives decoded PCM and a few control frames.

## Devices

The Xiaomi Bluetooth Remote 2 Pro (RC003-MS) has two Bluetooth paths:

| Path | Role |
| --- | --- |
| BLE GATT / Google ATVV | Remote microphone. 16 kHz, 120-byte IMA/DVI ADPCM frames |
| Bluetooth HID keyboard | Physical keys. The voice key is Android `KEYCODE_F5` (135) |

ATVV UUIDs and command bytes live in `protocol` (`Atvv`). The Mac receiver does not connect to the remote.

On Android 13+ / HyperOS a normal third-party app lacks `BLUETOOTH_PRIVILEGED` and cannot subscribe to ATVV. The AOSP shell (uid 2000) on the target tablet can. Field capture therefore stays in a uid-2000 helper.

## Two key paths

```
Confirm
  remote HID → tablet app
            → TLS relay (opaque forward)
            → Mac key frame (stream type 8, keyboard code 36)
            → CGEvent Return (vk 36)

Voice
  remote ATVV → helper (AtvvShellMain, uid 2000)
             → loopback TCP 127.0.0.1:14764 (loopback only)
             → tablet app
             → TLS relay
             → Mac posts Right Option to toggle Typeless
             → PCM into the existing virtual mic 「遥控器麦克风」
             → Typeless pastes text into the focused field
             → Right Option again on release
```

### Confirm → Return

Mac 0.1.16 hands a keyboard event whose code is 36 to `KeyInjector.postReturn`. 36 is the macOS Return key. Without Accessibility permission the receiver does not post the key.

The checked-in Android 0.1.0 Kotlin codec has stream types 1–7 only, so an APK built from this tree does not emit the confirm frame. The receiver implements that frame. The relay forwards application payloads without interpreting type 8.

### Voice → Right Option and the virtual mic

The helper delivers ATVV audio to the tablet app. The app sends start, PCM, and stop on the relay (or the same-site LAN shortcut).

When the Mac has a ready virtual mic and Accessibility permission, a start frame:

1. Force-releases Right Option
2. Posts Right Option (`kVK_RightOption` = `0x3D` with `NX_DEVICERALTKEYMASK` = `0x40`) to start Typeless
3. Holds a pre-roll for the cue wait (default 450 ms), then writes resampled PCM
4. After stop, drains a silence tail (default 250 ms) and posts Right Option again to stop Typeless

The injector does not synthesize Control, Shift, F19, or Fn. A key marked `function` is rejected and Right Option is released. A failed post also force-releases Right Option.

Typeless listens for Right Option, reads the virtual input 「遥控器麦克风」, and pastes text into the focused Mac field inside the UU session. This program does not recognize speech and does not write audio to disk.

The virtual device is an OpenRemoteAudio driver that is already installed:

| Role | Name | UID |
| --- | --- | --- |
| Input Typeless selects | 遥控器麦克风 | `OpenRemoteAudio_UID` |
| Hidden output the receiver writes | 遥控器麦克风（内部输出） | `OpenRemoteAudio_2_UID` |

The receiver does not change the system default input or output. If those defaults already point at the virtual device, the UI says so and leaves the change to the operator. Do not install BlackHole for this path.

## Relay

Both the tablet and the Mac dial out. Neither needs an inbound port. Do not put a VPN in front of this hop.

- TLS only. There is no plaintext listener.
- The operator chooses host and port. The server reads `RELAY_HOST` and `RELAY_PORT` (the code default port is **47631**). Clients type the same host and port into the UI.
- One shared token: `export RELAY_TOKEN=…` on the server, the same value in each client UI. The first frame must be the token. A wrong token is rejected and audio is not forwarded.
- If the certificate is not publicly trusted, paste the SHA-256 the process prints into the fingerprint field. Do not commit that fingerprint.
- One tablet and one Mac per token. Audio stays in memory.

Do not redial a remembered LAN address across sites. Use the relay when the tablet is on another network. The app may still use multicast discovery as a shorter path when it is on the same link and the gateway MAC matches.

### Mac reconnect

`RelayLink` in 0.1.16:

- TCP keepalive: idle 15s, interval 5s, count 3
- An application ping about every 10 seconds when nothing else is in flight
- If the oldest write stays unfinished for more than **12 seconds**, or the send callback fails, the UI shows 「中继没有响应，正在重连。」 and the link opens a new connection
- A callback from a connection that was just replaced must not cancel the new one

## Helper and reboot

See [helper.md](helper.md).

- `scripts/start-atvv-shell.sh` pushes the supervisor over adb and starts it with `setsid`, so closing the adb session does not kill it
- The on-device loop ignores `SIGHUP` and restarts `app_process` about a second after it exits
- The class is `dev.rugong.tabletremotevoice.shell.AtvvShellMain`, launched with `-Djava.class.path`, not with a `CLASSPATH` environment variable
- Bind `127.0.0.1:14764` only
- Open the app and tap 开始监听 before expecting “connected to 127.0.0.1:14764”
- `VoiceCaptureService` is not exported
- The loop does not need the USB cable to stay in. After a tablet reboot, run the start script once over USB

## What this tree’s tablet module actually builds

`app/` is 0.1.0. `VoiceCaptureService` opens `AtvvSession` in the app process and sends start / audio / stop. Mac 0.1.16 treats start and stop as the Typeless Right Option session. This module has no helper class, no port 14764, and no confirm-key frame.

In-process GATT is not the path verified on the target HyperOS tablet. The verified capture path is the uid-2000 helper. The scripts are here so that procedure has a home in the repo. Building `:app` from this tree does not create that helper.
