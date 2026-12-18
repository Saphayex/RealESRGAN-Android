#!/usr/bin/env bash
# ONLY the project-owned local disposable QEMU image; fail closed on other ADBs.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd -P)"
cd "$root"
[[ "${ANDROID_SERIAL:-}" == "emulator-5580" ]] || { echo 'QA refuses nonisolated serial'; exit 20; }
[[ "${ADB_SERVER_SOCKET:-}" == "tcp:127.0.0.1:5049" ]] || { echo 'QA refuses shared ADB server'; exit 21; }
[[ -x "${ESR_ADB:-/nonexistent}" ]] || { echo 'QA requires explicit SDK ADB'; exit 22; }
ADB=("$ESR_ADB" -s "$ANDROID_SERIAL")
target=com.resonance.realesrgan
apktest=com.resonance.realesrgan.qa/com.resonance.realesrgan.EsrgQa
pkg="${ESR_QA_APK:-$root/dist/RealESRGAN-1.0.0-x86_64.apk}"
output="${ESR_QA_OUT:-$root/state/qa-runs/$(date -u +%Y%m%dT%H%M%SZ)}"
mkdir -p "$output"
printf '%s\n' "$output" > "$root/state/qa-output.txt"
exec > >(tee "$output/run.log") 2>&1
phoneprop() { "${ADB[@]}" shell getprop "$1" | tr -d '\r'; }
[[ "$(phoneprop ro.product.cpu.abi)" == "x86_64" ]] || { echo 'QA refuses non-x86_64'; exit 23; }
[[ "$(phoneprop ro.kernel.qemu)$(phoneprop ro.boot.qemu)" == *1* ]] ||
  { echo 'QA requires a QEMU device'; exit 24; }
test -r "$pkg"
printf 'APK '; sha256sum "$pkg"
printf 'API: %s\nABI: %s\nBuild: %s\n' "$(phoneprop ro.build.version.sdk)" "$(phoneprop ro.product.cpu.abi)" "$(phoneprop ro.build.fingerprint)" | tee "$output/device.txt"
bash "$root/tests/emu/build-qa.sh" "$output/instrumentation.apk"
echo 'Disabling wireless and mobile networking on disposable emulator'
# Binder calls sometimes wait behind first-boot initialization in an unaccelerated emulator.
# Individual probes are bounded so the log says exactly which control did not answer.
offcmd() {
  printf 'network control: %s\n' "$*"
  timeout 90 "${ADB[@]}" shell "$@" || true
}
offcmd svc wifi disable
offcmd svc data disable
offcmd cmd connectivity airplane-mode enable
offcmd settings put global airplane_mode_on 1
offline=0
route4_check=
route6_check=
for _ in {1..12}; do
  if [[ "$(timeout 25 "${ADB[@]}" shell settings get global wifi_on | tr -d '\r')" == 0 ]] &&
     [[ "$(timeout 25 "${ADB[@]}" shell settings get global mobile_data | tr -d '\r')" == 0 ]] &&
     route4_check="$(timeout 25 "${ADB[@]}" shell ip -4 route get 192.0.2.1 2>&1 || true)" &&
     route6_check="$(timeout 25 "${ADB[@]}" shell ip -6 route get 2001:db8::1 2>&1 || true)" &&
     grep -qi 'unreachable' <<<"$route4_check" &&
     grep -qi 'unreachable' <<<"$route6_check"; then
    offline=1; break
  fi
  sleep 2
done
{
  for key in airplane_mode_on wifi_on mobile_data; do
    echo "$key=$(timeout 25 "${ADB[@]}" shell settings get global "$key" | tr -d '\r' || true)"
  done
  timeout 25 "${ADB[@]}" shell ip route show table all || true
  printf 'IPv4 route probe: %s\n' "$route4_check"
  printf 'IPv6 route probe: %s\n' "$route6_check"
  echo "offline_verified=$offline"
} | tee "$output/offline.txt"
if [[ "$offline" != 1 ]]; then
  echo 'Offline state not proven; do not report offline acceptance'
  [[ "${ESR_QA_REQUIRE_OFFLINE:-1}" == 0 ]] || exit 25
fi
# Device image and target are project-owned; resetting only this package makes it a true cold launch.
if "${ADB[@]}" shell pm path "$target" | grep -q '^package:'; then
  "${ADB[@]}" shell pm clear "$target"
fi
timeout 420 "${ADB[@]}" install -r "$pkg"
timeout 120 "${ADB[@]}" install -r "$output/instrumentation.apk"
timeout 35 "${ADB[@]}" logcat -c || true
"${ADB[@]}" logcat -v threadtime 'ESR-QA:I' 'RealESRGAN:I' 'AndroidRuntime:E' '*:S' > "$output/live-logcat.txt" 2>&1 &
live_log=$!
trap 'kill "$live_log" 2>/dev/null || true; wait "$live_log" 2>/dev/null || true' EXIT
"${ADB[@]}" shell input keyevent 82 || true
timeout 150 "${ADB[@]}" shell am start -W -n "$target/.MainActivity" | tee "$output/first-launch.txt"
grep -q '^Status: ok' "$output/first-launch.txt"
timeout 60 "${ADB[@]}" exec-out screencap -p > "$output/home.png" || true
timeout 60 "${ADB[@]}" shell uiautomator dump /sdcard/esr-home.xml > "$output/ui-dump.log" 2>&1 || true
timeout 40 "${ADB[@]}" pull /sdcard/esr-home.xml "$output/home.xml" >> "$output/ui-dump.log" 2>&1 || true
status=0
external="/sdcard/Android/data/$target/files/esr-qa-only/outputs"
for suite in ${ESR_QA_SUITES:-core ui photo tile}; do
  case "$suite" in quick|core|ui|photo|tile|tiny|photo-tiny) ;; *) echo "Unknown suite: $suite" >&2; exit 26;; esac
  echo "--- Instrumentation suite: $suite ---"
  if timeout 1200 "${ADB[@]}" shell am instrument -w -r -e suite "$suite" "$apktest" | tee "$output/$suite.txt" &&
     grep -q "^QA_PASS suite=$suite" "$output/$suite.txt"; then
    echo "Suite $suite PASS"
    # Recover independently completed images before a later slow suite can time out.
    if [[ "$suite" != quick ]]; then
      timeout 60 "${ADB[@]}" pull "$external" "$output/native-results-after-$suite" || true
    fi
  else
    echo "Suite $suite FAIL or timeout"
    status=1
    timeout 45 "${ADB[@]}" shell am force-stop "$target" || true
  fi
  timeout 40 "${ADB[@]}" logcat -d -v threadtime 'ESR-QA:I' 'RealESRGAN:I' 'AndroidRuntime:E' '*:S' > "$output/$suite-logcat.txt" || true
  timeout 35 "${ADB[@]}" shell dumpsys meminfo "$target" > "$output/$suite-meminfo.txt" || true
  timeout 40 "${ADB[@]}" shell am force-stop "$target" || true
done
timeout 120 "${ADB[@]}" pull "$external" "$output/native-results" || true
echo "QA run status: $status; report: $output"
exit "$status"
