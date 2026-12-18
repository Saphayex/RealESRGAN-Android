#!/usr/bin/env bash
# Upgrade and exercise only the project-owned local disposable QEMU image.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd -P)"
cd "$root"
qa_home="${ANDROID_USER_HOME:-}"
source "${ESR_DEPS_ENV:-$root/deps/env.sh}"
export ANDROID_USER_HOME="$qa_home"
[[ "${ANDROID_SERIAL:-}" == "emulator-5582" && "${ADB_SERVER_SOCKET:-}" == "tcp:127.0.0.1:5051" ]] ||
  { echo 'Candidate QA refuses nonisolated ADB'; exit 30; }
[[ -x "${ESR_ADB:-/nonexistent}" ]] || { echo 'QA requires explicit SDK adb path'; exit 31; }
frozen_dir="$(cat "$root/state/qa-output.txt")"
grep -q '^QA_PASS suite=core' "$frozen_dir/core.txt" &&
grep -q '^QA_PASS suite=ui' "$frozen_dir/ui.txt" ||
  { echo 'Candidate QA should follow baseline CPU/UI acceptance'; exit 32; }
if ! grep -q '^QA run status:' "$frozen_dir/run.log"; then
  [[ "${ESR_TELEMETRY_ALLOW_INDEPENDENT:-0}" == 1 ]] ||
    { echo 'Frozen test remains active; defer or explicitly approve a distinct VM'; exit 32; }
fi
adb=("$ESR_ADB" -s "$ANDROID_SERIAL")
phoneprop() { timeout 25 "${adb[@]}" shell getprop "$1" | tr -d '\r'; }
[[ "$(phoneprop ro.product.cpu.abi)" == x86_64 && "$(phoneprop ro.kernel.qemu)$(phoneprop ro.boot.qemu)" == *1* ]] ||
  { echo 'Candidate QA requires the dedicated x86_64 QEMU'; exit 33; }
base="$root/dist/RealESRGAN-1.0.0-x86_64.apk"
candidate="${1:-$root/state/v101-packaging/dist/RealESRGAN-1.0.1-x86_64.apk}"
mode="${ESR_V101_QA_MODE:-telemetry}"
case "$mode" in
  telemetry)
    logroot="$root/state/v101-emu"
    apktest=com.resonance.realesrgan.telemetryqa/com.resonance.realesrgan.TelemetryQa
    pass='^TELEMETRY_PASS$'
    args=(-e candidateVersion 1.0.1)
    ;;
  photo-tiny)
    logroot="$root/state/v101-photo-tiny-emu"
    apktest=com.resonance.realesrgan.qa/com.resonance.realesrgan.EsrgQa
    pass='^QA_PASS suite=photo-tiny$'
    args=(-e suite photo-tiny)
    ;;
  *) echo 'Unknown v1.0.1 QA mode'; exit 29;;
esac
out="${ESR_TELEMETRY_OUT:-$logroot/runs/$(date -u +%Y%m%dT%H%M%SZ)}"
mkdir -p "$out"
printf '%s\n' "$out" > "$logroot/output.txt"
python3 "$root/tests/telemetry/compare_payload.py" "$base" "$candidate" > "$out/payload.json"
bt="${BUILD_TOOLS:-$ANDROID_HOME/build-tools/37.0.0}"
aapt="$bt/aapt2"
"$bt/apksigner" verify --verbose --print-certs -Werr "$candidate" > "$out/candidate-signature.txt"
"$bt/apksigner" verify --print-certs -Werr "$base" > "$out/frozen-signature.txt"
candidate_cert="$(grep 'certificate SHA-256 digest:' "$out/candidate-signature.txt")"
frozen_cert="$(grep 'certificate SHA-256 digest:' "$out/frozen-signature.txt")"
[[ "$candidate_cert" == "$frozen_cert" && -n "$candidate_cert" ]] ||
  { echo 'Candidate signature does not match frozen app'; exit 37; }
"$bt/zipalign" -c -P 16 4 "$candidate"
"$aapt" dump badging "$candidate" > "$out/badging.txt"
grep -q "package: name='com.resonance.realesrgan' versionCode='10001' versionName='1.0.1'" "$out/badging.txt"
"$aapt" dump permissions "$candidate" > "$out/permissions.txt"
if grep -E 'uses-permission|^[[:space:]]*permission:' "$out/permissions.txt"; then
  echo 'Unexpected candidate permission; refusing install'
  exit 36
fi
if [[ "$mode" == telemetry ]]; then
  bash "$root/tests/telemetry/build-qa.sh" "$out/test-qa.apk"
else
  bash "$root/tests/emu/build-qa.sh" "$out/test-qa.apk"
fi
timeout 420 "${adb[@]}" install -r "$candidate" | tee "$out/candidate-install.txt"
timeout 120 "${adb[@]}" install -r "$out/test-qa.apk" | tee "$out/test-install.txt"
"${adb[@]}" logcat -v threadtime 'ESR-TELEMETRY-QA:I' 'ESR-QA:I' 'RealESRGAN:I' 'AndroidRuntime:E' '*:S' > "$out/live-logcat.txt" 2>&1 &
logger=$!
trap 'kill "$logger" 2>/dev/null || true; wait "$logger" 2>/dev/null || true' EXIT
ret=0
timeout 1200 "${adb[@]}" shell am instrument -w -r "${args[@]}" "$apktest" |
  tee "$out/$mode.txt" || ret=1
grep -q "$pass" "$out/$mode.txt" || ret=1
if [[ "$mode" == telemetry ]]; then
  timeout 90 "${adb[@]}" pull /sdcard/Android/data/com.resonance.realesrgan/files/esr-telemetry-qa-only/telemetry-active.png "$out/telemetry-active.png" || true
else
  timeout 90 "${adb[@]}" pull /sdcard/Android/data/com.resonance.realesrgan/files/esr-qa-only/outputs "$out/native-results" || true
fi
printf 'Candidate %s QA exit=%s; report=%s\n' "$mode" "$ret" "$out"
exit "$ret"
