#!/usr/bin/env bash
set -euo pipefail
umask 077
export LC_ALL=C.UTF-8
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
SOURCE="$ROOT/app/src/main"
DEPS_ENV=${ESR_DEPS_ENV:-"$ROOT/deps/env.sh"}
# A distinct shell environment can be provided for reproducibility on a second Linux host.
if [[ -f "$DEPS_ENV" ]]; then
    # shellcheck source=/dev/null
    source "$DEPS_ENV"
fi
: "${JAVA_HOME:?Set JAVA_HOME to JDK 21}"
: "${ANDROID_HOME:?Set ANDROID_HOME to Android SDK with platform 37}"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to Android NDK r27c or newer}"
: "${ESR_NCNN_ROOT:?Set ESR_NCNN_ROOT to official ncnn 20250503 Android Vulkan directory}"
export PATH="$JAVA_HOME/bin:$PATH"
BT=${BUILD_TOOLS:-"$ANDROID_HOME/build-tools/37.0.0"}
PLATFORM=${ANDROID_JAR:-"$ANDROID_HOME/platforms/android-37/android.jar"}
if [[ ! -f "$PLATFORM" && -f "$ANDROID_HOME/platforms/android-37.0/android.jar" ]]; then
    PLATFORM="$ANDROID_HOME/platforms/android-37.0/android.jar"
fi
TOOLCHAIN="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake"
LLVM="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
BUILD_ROOT=${ESR_BUILD_ROOT:-"$ROOT/build"}
OUT=${ESR_OUT_DIR:-"$ROOT/dist"}
SIGNING=${ESR_SIGNING_DIR:-"$ROOT/deps/private-signing"}
VERSION=1.0.1    # Match app/src/main/AndroidManifest.xml.
JOBS=${ESR_BUILD_JOBS:-2}
NINJA=$(command -v ninja) || { echo "ninja not found" >&2; exit 2; }
usage() {
    echo "usage: bash build.sh [arm64-v8a|x86_64|all]" >&2
    exit 2
}
case ${1:-arm64-v8a} in
    arm64-v8a) ABIS=(arm64-v8a);;
    x86_64) ABIS=(x86_64);;
    all) ABIS=(arm64-v8a x86_64);;
    *) usage;;
esac
(( $# <= 1 )) || usage

for tool in aapt2 d8 apksigner zipalign; do
    [[ -x "$BT/$tool" ]] || { echo "Missing Android build tool: $BT/$tool" >&2; exit 2; }
done
for tool in cmake ninja javac jar keytool flock python3; do
    command -v "$tool" >/dev/null || { echo "Missing build command: $tool" >&2; exit 2; }
done
for file in "$PLATFORM" "$TOOLCHAIN" "$BT/core-lambda-stubs.jar" "$SOURCE/cpp/CMakeLists.txt" \
    "$SOURCE/java/com/resonance/realesrgan/MainActivity.java"; do
    test -f "$file" || { echo "Missing build input: $file" >&2; exit 2; }
done
mkdir -p "$OUT" "$BUILD_ROOT"
install -d -m 700 "$SIGNING"

create_key() (
    # Keep the same non-distributed key for updates and for both builds.
    flock 9
    if [[ -e "$SIGNING/realesrgan.p12" || -e "$SIGNING/passfile" ]]; then
        [[ -s "$SIGNING/realesrgan.p12" && -s "$SIGNING/passfile" ]] || {
            echo "Incomplete signing directory; recover the signing key and passfile, do not replace either" >&2
            exit 3
        }
    else
        KEY_TMP=$(mktemp -d "$SIGNING/.signing-XXXXXXXX")
        python3 -c 'import secrets; print(secrets.token_urlsafe(36))' > "$KEY_TMP/passfile"
        keytool -genkeypair -noprompt -alias realesrgan -keyalg RSA -keysize 3072 \
            -validity 10000 -storetype PKCS12 -keystore "$KEY_TMP/realesrgan.p12" \
            -storepass:file "$KEY_TMP/passfile" -dname "CN=Real-ESRGAN Offline Android"
        mv -- "$KEY_TMP/realesrgan.p12" "$SIGNING/realesrgan.p12"
        mv -- "$KEY_TMP/passfile" "$SIGNING/passfile"
        rmdir "$KEY_TMP"
    fi
) 9>"$SIGNING/.lock"
create_key

source_snapshot() (
    cd "$ROOT"
    {
        find app/src/main -type f -print0
        printf '%s\0' build.sh build-tools/check_apk.py
    } | sort -z | xargs -0 sha256sum
)
SOURCE_SNAPSHOT=$(source_snapshot)

for ABI in "${ABIS[@]}"; do
    ABIBUILD="$BUILD_ROOT/$ABI"
    mkdir -p "$ABIBUILD"
    exec 8>"$ABIBUILD/.lock"
    flock 8
    WORK=$(mktemp -d "$ABIBUILD/apk-XXXXXXXX")
    mkdir -p "$WORK/classes" "$WORK/dex" "$WORK/gen"
    DEST="$OUT/RealESRGAN-$VERSION-$ABI"
    echo "== $ABI: compiling native inference =="
    cmake -S "$SOURCE/cpp" -B "$ABIBUILD/native" -G Ninja \
        -DCMAKE_MAKE_PROGRAM="$NINJA" -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" -DANDROID_NDK="$ANDROID_NDK_HOME" \
        -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static \
        -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
        -Dncnn_DIR="$ESR_NCNN_ROOT/$ABI/lib/cmake/ncnn"
    cmake --build "$ABIBUILD/native" --target realesrgan_jni --parallel "$JOBS"
    NATIVE="$ABIBUILD/native/librealesrgan_jni.so"
    test -s "$NATIVE"
    "$LLVM/llvm-strip" --strip-unneeded -o "$WORK/librealesrgan_jni.so" "$NATIVE"
    "$LLVM/llvm-readelf" -d "$WORK/librealesrgan_jni.so" >"$WORK/elf-dynamic.txt"
    if grep -Eq '(NEEDED.*(libc\+\+_shared|libncnn|libomp)|RPATH|RUNPATH|TEXTREL)' "$WORK/elf-dynamic.txt"; then
        echo "Unexpected dynamic dependency, RPATH/RUNPATH or TEXTREL" >&2
        cat "$WORK/elf-dynamic.txt" >&2
        exit 4
    fi
    echo "== $ABI: compiling Android application =="
    "$BT/aapt2" compile --dir "$SOURCE/res" -o "$WORK/res.zip"
    "$BT/aapt2" link -I "$PLATFORM" --manifest "$SOURCE/AndroidManifest.xml" \
        -A "$SOURCE/assets" -0 .bin -0 .param --java "$WORK/gen" \
        -o "$WORK/application.apk" "$WORK/res.zip"
    mapfile -d '' JAVA_FILES < <(find "$SOURCE/java" "$WORK/gen" -name '*.java' -print0 | sort -z)
    javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -g:source,lines \
        -bootclasspath "$PLATFORM:$BT/core-lambda-stubs.jar" \
        -d "$WORK/classes" "${JAVA_FILES[@]}"
    jar --create --file "$WORK/input.jar" -C "$WORK/classes" .
    "$BT/d8" --release --min-api 29 --lib "$PLATFORM" --output "$WORK/dex" "$WORK/input.jar"
    python3 - "$WORK" "$ABI" <<'PY'
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED, ZIP_STORED
import sys
work, abi = Path(sys.argv[1]), sys.argv[2]
with ZipFile(work / "application.apk", "a") as apk:
    for dex in sorted((work / "dex").glob("classes*.dex")):
        apk.write(dex, dex.name, compress_type=ZIP_DEFLATED)
    apk.write(work / "librealesrgan_jni.so",
              f"lib/{abi}/librealesrgan_jni.so", compress_type=ZIP_STORED)
PY
    echo "== $ABI: 16 KiB alignment, signing, verification =="
    "$BT/zipalign" -f -P 16 4 "$WORK/application.apk" "$WORK/aligned.apk"
    "$BT/apksigner" sign --ks "$SIGNING/realesrgan.p12" --ks-key-alias realesrgan \
        --ks-pass "file:$SIGNING/passfile" --v1-signing-enabled false --v2-signing-enabled true \
        --v3-signing-enabled true --v4-signing-enabled false \
        --out "$WORK/signed.apk" "$WORK/aligned.apk"
    "$BT/apksigner" verify --verbose --print-certs -Werr "$WORK/signed.apk" | tee "$WORK/signature.txt"
    "$BT/zipalign" -c -P 16 4 "$WORK/signed.apk"
    "$BT/aapt2" dump badging "$WORK/signed.apk" > "$WORK/badging.txt"
    "$BT/aapt2" dump permissions "$WORK/signed.apk" > "$WORK/permissions.txt"
    "$BT/aapt2" dump xmltree --file AndroidManifest.xml "$WORK/signed.apk" > "$WORK/manifest.txt"
    if grep -Eq 'uses-permission|^[[:space:]]*permission:' "$WORK/permissions.txt"; then
        echo "Unexpected permission in APK:" >&2; cat "$WORK/permissions.txt" >&2; exit 5
    fi
    grep -Fq "package: name='com.resonance.realesrgan' versionCode='10001' versionName='$VERSION'" "$WORK/badging.txt"
    grep -Fq "launchable-activity: name='com.resonance.realesrgan.MainActivity'" "$WORK/badging.txt"
    grep -Fq "native-code: '$ABI'" "$WORK/badging.txt"
    for flag in allowBackup extractNativeLibs usesCleartextTraffic; do
        grep -Eq ":$flag\(0x[0-9a-f]+\)=false$" "$WORK/manifest.txt"
    done
    python3 "$ROOT/build-tools/check_apk.py" "$WORK/signed.apk" "$ABI" | tee "$WORK/payload.txt"
    if [[ $(source_snapshot) != "$SOURCE_SNAPSHOT" ]]; then
        echo "Build inputs changed during compilation; wait for source freeze and rerun" >&2
        exit 6
    fi
    printf '%s\n' "$SOURCE_SNAPSHOT" > "$WORK/source.sha256"
    install -m 644 "$WORK/signature.txt" "$DEST.signature.txt"
    install -m 644 "$WORK/badging.txt" "$DEST.badging.txt"
    install -m 644 "$WORK/permissions.txt" "$DEST.permissions.txt"
    install -m 644 "$WORK/manifest.txt" "$DEST.manifest.txt"
    install -m 644 "$WORK/payload.txt" "$DEST.payload.txt"
    install -m 644 "$WORK/elf-dynamic.txt" "$DEST.elf-dynamic.txt"
    install -m 644 "$WORK/source.sha256" "$DEST.source.sha256"
    install -m 644 "$WORK/signed.apk" "$DEST.apk.tmp"
    mv -f -- "$DEST.apk.tmp" "$DEST.apk"
    (cd "$OUT"; sha256sum "$(basename -- "$DEST.apk")" | tee "$(basename -- "$DEST.apk").sha256")
    # These are only the new staging files created by this invocation.
    if [[ ${ESR_KEEP_WORK:-0} != 1 ]]; then
        rm -rf -- "$WORK"
    fi
    flock -u 8
done
