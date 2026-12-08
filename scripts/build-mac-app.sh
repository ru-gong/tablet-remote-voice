#!/bin/sh
# Build a local .app. Run this on a Mac. It does not install a driver and
# does not change the system default input or output.
set -eu
cd "$(dirname "$0")/../mac"
swift build -c release
APP="平板遥控语音接收端.app"
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS"
cp .build/release/TabletVoiceReceiver "$APP/Contents/MacOS/TabletVoiceReceiver"
cp Info.plist "$APP/Contents/Info.plist"
echo "已生成 mac/$APP"
