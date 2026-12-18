#!/usr/bin/env bash
set -euo pipefail
umask 077
root="$(cd "$(dirname "$0")/../.." && pwd -P)"
source "${ESR_DEPS_ENV:-$root/deps/env.sh}"
apk="${1:-$root/state/qa-instrumentation.apk}"
work="$(mktemp -d "${TMPDIR:-/tmp}/esr-qa-build-XXXXXX")"
keydir="${ESR_SIGNING_DIR:-$root/deps/private-signing}"
bt="${BUILD_TOOLS:-$ANDROID_HOME/build-tools/37.0.0}"
jar="${ANDROID_JAR:-$ANDROID_HOME/platforms/android-37/android.jar}"
if [[ ! -f "$jar" && -f "$ANDROID_HOME/platforms/android-37.0/android.jar" ]]; then
  jar="$ANDROID_HOME/platforms/android-37.0/android.jar"
fi
mkdir -p "$work"/{assets,classes,include,dex}
src="$root/tests/emu/java/com/resonance/realesrgan/EsrgQa.java"
cp -- "$root"/tests/fixtures/*.png "$root"/tests/fixtures/*.jpg "$work/assets"
"$bt/aapt2" link -I "$jar" --manifest "$root/tests/emu/AndroidManifest.xml" -A "$work/assets" -o "$work/unsigned.apk"
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -g:source,lines \
  -bootclasspath "$jar:$bt/core-lambda-stubs.jar" \
  -sourcepath "$root/app/src/main/java" -d "$work/classes" "$src"
# Deliberately exclude all production .class files: tests invoke installed application classes.
mkdir -p "$work/include/com/resonance/realesrgan"
cp -- "$work"/classes/com/resonance/realesrgan/EsrgQa*.class "$work/include/com/resonance/realesrgan/"
jar --create --file "$work/test.jar" -C "$work/include" .
"$bt/d8" --release --min-api 29 --lib "$jar" --output "$work/dex" "$work/test.jar"
python3 - "$work" <<'PY'
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
import sys
p = Path(sys.argv[1])
with ZipFile(p/'unsigned.apk', 'a') as z:
    z.write(p/'dex/classes.dex', 'classes.dex', ZIP_DEFLATED)
PY
"$bt/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
"$bt/apksigner" sign --ks "$keydir/realesrgan.p12" --ks-key-alias realesrgan \
    --ks-pass "file:$keydir/passfile" --v1-signing-enabled false --v2-signing-enabled true \
    --v3-signing-enabled true --v4-signing-enabled false --out "$work/signed.apk" "$work/aligned.apk"
"$bt/apksigner" verify "$work/signed.apk"
install -m 644 "$work/signed.apk" "$apk.tmp"
mv -f -- "$apk.tmp" "$apk"
printf 'Verified test-only instrumentation APK: %s\n' "$apk"
