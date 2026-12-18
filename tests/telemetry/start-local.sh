#!/usr/bin/env bash
# Separate AVD, temp data, log directory and ADB server for candidate-only QA.
set -euo pipefail
project="$(cd "$(dirname "$0")/../.." && pwd -P)"
source "${ESR_DEPS_ENV:-$project/deps/env.sh}"
case "${ESR_V101_QA_MODE:-telemetry}" in
    telemetry) root="$project/state/v101-emu";;
    photo-tiny) root="$project/state/v101-photo-tiny-emu";;
    *) echo 'Unknown v1.0.1 QA mode'; exit 29;;
esac
run="$root/runs/$(date -u +%Y%m%dT%H%M%SZ)"
candidate="${1:-$project/state/v101-packaging/dist/RealESRGAN-1.0.1-x86_64.apk}"
test -s "$candidate"
mkdir -p "$run"
printf '%s\n' "$run" > "$root/launcher-output.txt"
exec > >(tee "$run/launcher.log") 2>&1
frozen_dir="$(cat "$project/state/qa-output.txt")"
if ! grep -q '^QA run status:' "$frozen_dir/run.log"; then
  [[ "${ESR_TELEMETRY_ALLOW_INDEPENDENT:-0}" == 1 ]] ||
    { echo 'Baseline is still active; candidate VM not started'; exit 32; }
fi

store="$(mktemp -d /tmp/esr-v101-telemetry-avd-XXXXXXXX)"
printf '%s\n' "$store" > "$run/temp-avd.txt"
mkdir -p "$store"/{avd/EsrTelemetryV101.avd,home}
export HOME="$store/home"
export ANDROID_EMULATOR_HOME="$store/home"
export ANDROID_USER_HOME="$store/home"
export ANDROID_AVD_HOME="$store/avd"
export ANDROID_I_WANT_MY_TCG=yes
export LD_LIBRARY_PATH="$ANDROID_HOME/emulator/lib64:$ANDROID_HOME/emulator/lib64/qt/lib:${LD_LIBRARY_PATH:-}"
export ADB_SERVER_SOCKET=tcp:127.0.0.1:5051
export ANDROID_ADB_SERVER_PORT=5051
export ANDROID_SERIAL=emulator-5582
export ESR_ADB="$ANDROID_HOME/platform-tools/adb"
export ESR_TELEMETRY_OUT="$run"
cat > "$ANDROID_AVD_HOME/EsrTelemetryV101.ini" <<CFG
avd.ini.encoding=UTF-8
path=$ANDROID_AVD_HOME/EsrTelemetryV101.avd
target=android-29
CFG
cat > "$ANDROID_AVD_HOME/EsrTelemetryV101.avd/config.ini" <<'CFG'
AvdId=EsrTelemetryV101
avd.ini.displayname=Real-ESRGAN 1.0.1 isolated telemetry QA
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
hw.ramSize=1536
hw.sensors.proximity=no
hw.camera.back=none
hw.camera.front=none
hw.keyboard=yes
hw.sdCard=no
image.sysdir.1=system-images/android-29/default/x86_64/
PlayStore.enabled=false
CFG
data="$ANDROID_AVD_HOME/EsrTelemetryV101.avd/userdata-qemu.img"
truncate -s 2G "$data"
"$ANDROID_HOME/emulator/bin64/mkfs.ext4" -q -F "$data"
"$ESR_ADB" -P 5051 start-server
"$ANDROID_HOME/emulator/emulator" -avd EsrTelemetryV101 -port 5582 -no-snapshot \
    -no-audio -no-window -no-boot-anim -accel off -no-metrics -gpu swangle -feature -Vulkan \
    -cores 1 -memory 1536 -data "$data" -show-kernel \
    -qemu -icount shift=1,align=off,sleep=on > "$run/emu-process.log" 2>&1 &
emu=$!
trap 'kill "$emu" 2>/dev/null || true; wait "$emu" 2>/dev/null || true; timeout 15 "$ESR_ADB" -P 5051 kill-server 2>/dev/null || true' EXIT
ready=0
limit=$((SECONDS + 600))
while (( SECONDS < limit )); do
    kill -0 "$emu" || { echo 'Candidate QEMU exited during boot'; exit 34; }
    if [[ "$(timeout 12 "$ESR_ADB" -s "$ANDROID_SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)" == 1 ]]; then
        timeout 20 "$ESR_ADB" -s "$ANDROID_SERIAL" shell getprop ro.build.version.sdk > "$run/api.txt"
        echo "QEMU isolated on $ANDROID_SERIAL, ADB port 5051, API $(tr -d '\r' < "$run/api.txt")"
        ready=1
        break
    fi
    sleep 2
done
[[ "$ready" == 1 ]] || { echo 'Candidate boot timeout; not tested'; exit 35; }
timeout 30 "$ESR_ADB" -s "$ANDROID_SERIAL" shell input keyevent 82 || true
bash "$project/tests/telemetry/run-candidate.sh" "$candidate"
