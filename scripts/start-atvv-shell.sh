#!/bin/sh
# Start the uid-2000 ATVV helper so it outlives this adb session.
# Unlock the tablet and tap 开始监听 first. The helper does not read relay settings.
# app_process does not run ActivityThread.main(); the helper installs BluetoothServiceManager itself.
set -eu
serial=${1:-}
adb_cmd() {
  if [ -n "$serial" ]; then
    adb -s "$serial" "$@"
  else
    adb "$@"
  fi
}
here=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
adb_cmd push "$here/atvv-shell-loop.sh" /data/local/tmp/atvv-shell-loop.sh
adb_cmd shell 'chmod 755 /data/local/tmp/atvv-shell-loop.sh
if ps -A 2>/dev/null | grep -q AtvvShellMain; then echo already-running; exit 0; fi
if ps 2>/dev/null | grep -q AtvvShellMain; then echo already-running; exit 0; fi
setsid /system/bin/sh /data/local/tmp/atvv-shell-loop.sh </dev/null >/data/local/tmp/atvv-shell.log 2>&1 &
echo started'
echo "日志在平板 /data/local/tmp/atvv-shell.log 。拔掉 USB 后再 adb shell cat /data/local/tmp/atvv-shell.pid 仍应能 kill -0。"
