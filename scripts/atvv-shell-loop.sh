#!/system/bin/sh
# On-device supervisor. Started with setsid so adb's shell exit does not kill it.
# Ignores SIGHUP. Restarts the helper if app_process exits. Reboot still needs
# the computer script once; this loop does not need the USB cable to stay in.
trap '' HUP
echo $$ >/data/local/tmp/atvv-shell.pid
while true; do
  APK=$(pm path dev.rugong.tabletremotevoice | sed 's/^package://' | tr -d '\r')
  if [ -z "$APK" ]; then
    echo "AtvvShell: 还没安装平板遥控语音，2 秒后再找。"
    sleep 2
    continue
  fi
  app_process -Djava.class.path="$APK" /system/bin dev.rugong.tabletremotevoice.shell.AtvvShellMain
  echo "AtvvShell: 进程退出，1 秒后重新拉起。"
  sleep 1
done
