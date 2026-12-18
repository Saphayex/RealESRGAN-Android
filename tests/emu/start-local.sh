#!/usr/bin/env bash
set -euo pipefail
project="$(cd "$(dirname "$0")/../.." && pwd -P)"
source "$project/deps/env.sh"
store="${ESR_EMU_HOME:-/tmp/esr-qa-emulator-$(id -u)}"
mkdir -p "$store"/{avd/EsrQALocal.avd,home}
export HOME="$store/home"
export ANDROID_EMULATOR_HOME="$store/home"
export LD_LIBRARY_PATH="$ANDROID_HOME/emulator/lib64:$ANDROID_HOME/emulator/lib64/qt/lib:${LD_LIBRARY_PATH:-}"
export ANDROID_I_WANT_MY_TCG=yes
export ANDROID_USER_HOME="$store/home"
export ANDROID_AVD_HOME="$store/avd"
export ADB_SERVER_SOCKET=tcp:127.0.0.1:5049
export ANDROID_ADB_SERVER_PORT=5049
adb="$ANDROID_HOME/platform-tools/adb"
adbport=5580
cat > "$ANDROID_AVD_HOME/EsrQALocal.ini" <<CFG
avd.ini.encoding=UTF-8
path=$ANDROID_AVD_HOME/EsrQALocal.avd
target=android-29
CFG
cat > "$ANDROID_AVD_HOME/EsrQALocal.avd/config.ini" <<'CFG'
AvdId=EsrQALocal
avd.ini.displayname=RealESRGAN isolated software QA
avd.ini.encoding=UTF-8
abi.type=x86_64
disk.dataPartition.size=2147483648
hw.cpu.arch=x86_64
hw.cpu.ncore=1
hw.gpu.enabled=yes
hw.gpu.mode=swangle
hw.lcd.density=120
hw.lcd.height=634
hw.lcd.width=288
hw.ramSize=2048
hw.sensors.proximity=no
hw.camera.back=none
hw.camera.front=none
hw.keyboard=yes
hw.sdCard=no
image.sysdir.1=system-images/android-29/default/x86_64/
PlayStore.enabled=false
CFG
data="$ANDROID_AVD_HOME/EsrQALocal.avd/userdata-qemu.img"
if [[ ! -e "$data" ]]; then
  truncate -s 2G "$data"
  "$ANDROID_HOME/emulator/bin64/mkfs.ext4" -q -F "$data"
fi
"$adb" -P "$ANDROID_ADB_SERVER_PORT" start-server
export ESR_ADB="$adb"
export ANDROID_SERIAL=emulator-5580
"$ANDROID_HOME/emulator/emulator" -avd EsrQALocal -port "$adbport" -no-snapshot -no-audio -no-window -no-boot-anim -accel off -no-metrics -gpu swangle -feature -Vulkan  -cores 1 -memory 2048 -data "$data" -show-kernel -qemu -icount shift=1,align=off,sleep=on > "$project/state/emu-process.log" 2>&1 &
emu=$!
trap 'kill "$emu" 2>/dev/null || true; wait "$emu" 2>/dev/null || true' EXIT
for ((i=0;i<240;i++)); do
  kill -0 "$emu" || exit 12
  if [[ "$("$adb" -s "$ANDROID_SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; then
    "$adb" -s "$ANDROID_SERIAL" shell getprop ro.build.version.sdk > "$project/state/emu-api.txt"
    printf "%s\n" "$ANDROID_SERIAL" > "$project/state/emu-ready"
    break
  fi
  if ((i%10==0)); then "$adb" devices -l; fi
  sleep 2
done
test -s "$project/state/emu-ready"
cd "$project"
for ((i=0;i<1800;i++)); do
  kill -0 "$emu" || exit 12
  if [[ -f state/qa-go ]] && [[ -f tests/emu/run-app.sh ]]; then
    bash tests/emu/run-app.sh
    exit
  fi
  sleep 2
done
exit 23
