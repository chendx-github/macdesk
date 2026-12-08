#!/usr/bin/env bash
# MacDesk —— 免 Gradle 的本地构建脚本（aapt2 → javac → d8 → zipalign → apksigner）
# 用法：
#   ./build.sh            # 只编译，产出 build/macdesk.apk
#   ./build.sh install    # 编译并 adb install -r
#   ./build.sh run        # 编译、安装并启动
#   ./build.sh logcat     # 查看日志
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-$HOME/android-sdk}"
BT="$SDK/build-tools/37.0.0"
PLATFORM_JAR="$SDK/platforms/android-37/android.jar"
APP_ID="com.macwin.app"
MIN_SDK=26
TARGET_SDK=37
VERSION_CODE=1
VERSION_NAME="0.1.0"

OUT="$ROOT/build"
APK_UNSIGNED="$OUT/unsigned.apk"
APK_ALIGNED="$OUT/aligned.apk"
APK_FINAL="$OUT/macdesk.apk"
KEYSTORE="$ROOT/keys/debug.keystore"
KS_PASS="android"
KS_ALIAS="macdesk"

die() { echo "错误: $*" >&2; exit 1; }

[ -x "$BT/aapt2" ] || die "找不到 $BT/aapt2（请设置 ANDROID_SDK_ROOT）"
[ -f "$PLATFORM_JAR" ] || die "找不到 $PLATFORM_JAR"

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/gen" "$OUT/dex"

# 远端设备侧 server（app/server-remote/**）单独编译成一份 dex，塞进 APK 的 assets。
# 为什么必须在 aapt2 link 之前：assets 是 link 阶段从 -A 目录一次性收进去的，
# 这一步之后才产出 dex 的话，APK 里的 assets 还是上一轮的旧文件。
# 为什么要单独一份 dex：它要在**别人的设备**上以 shell 身份 app_process 跑，
# 不能依赖本 APK 的 classes.dex，也不能碰 Shizuku/AIDL（那边根本没有）。
echo "==> [srv] 远端 server dex（app/server-remote → assets/macdesk-remote.dex）"
mkdir -p "$ROOT/app/assets"
rm -f "$ROOT/app/assets/macdesk-remote.dex"
mkdir -p "$OUT/remote-classes" "$OUT/remote-dex"
find "$ROOT/app/server-remote" -name '*.java' > "$OUT/remote-sources.txt"
javac -nowarn -encoding UTF-8 -source 17 -target 17 \
    -classpath "$PLATFORM_JAR" \
    -d "$OUT/remote-classes" @"$OUT/remote-sources.txt"
find "$OUT/remote-classes" -name '*.class' > "$OUT/remote-classes.txt"
# 用 build-tools 自带的 d8 就行：这份源码零外部 jar（不涉及 Shizuku 的 AIDL jar，
# 那才是上方主 dex 步骤要挑 R8 的原因）
"$BT/d8" --lib "$PLATFORM_JAR" --min-api "$MIN_SDK" --output "$OUT/remote-dex" \
    @"$OUT/remote-classes.txt"
mv "$OUT/remote-dex/classes.dex" "$ROOT/app/assets/macdesk-remote.dex"
echo "    $(du -h "$ROOT/app/assets/macdesk-remote.dex" | cut -f1) $ROOT/app/assets/macdesk-remote.dex"

echo "==> [1/6] aapt2 compile"
"$BT/aapt2" compile --dir "$ROOT/app/res" -o "$OUT/res.zip"

echo "==> [2/6] aapt2 link"
"$BT/aapt2" link \
    -o "$OUT/base.apk" \
    -I "$PLATFORM_JAR" \
    --manifest "$ROOT/app/AndroidManifest.xml" \
    --java "$OUT/gen" \
    --min-sdk-version "$MIN_SDK" \
    --target-sdk-version "$TARGET_SDK" \
    --version-code "$VERSION_CODE" \
    --version-name "$VERSION_NAME" \
    -A "$ROOT/app/assets" \
    --auto-add-overlay \
    "$OUT/res.zip"

echo "==> [3/7] aidl"
# 自定义 AIDL（V3 控制面）。-I 里放了一份框架 Parcelable 的最小声明
# （app/aidl/framework/android/view/Surface.aidl），android.jar 里没有 .aidl，
# 直接 -p android.jar 会报 syntax error。framework/ 下的声明只用于解析类型，不单独编译。
# 注意：aidl 必须一个文件一次调用。多个 INPUT 放在一次调用里时，它会把最后一个当成
# OUTPUT 并覆盖源 .aidl（2026-11-21 实测）。
while IFS= read -r f; do
    "$BT/aidl" -I"$ROOT/app/aidl" -I"$ROOT/app/aidl/framework" -o "$OUT/gen" "$f"
done < <(find "$ROOT/app/aidl" -name '*.aidl' -not -path '*/framework/*')

echo "==> [4/7] javac"
# 2026-11-21 ticket01: probe 实验台纳入构建（裁决见 .wiki/conventions）
find "$ROOT/app/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -nowarn -encoding UTF-8 -source 17 -target 17 \
    -classpath "$PLATFORM_JAR:$ROOT/libs/shizuku-api.jar:$ROOT/libs/shizuku-provider.jar:$ROOT/libs/shizuku-shared.jar:$ROOT/libs/shizuku-aidl.jar" \
    -d "$OUT/classes" @"$OUT/sources.txt"

echo "==> [5/7] dex"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
JARS="$ROOT/libs/shizuku-api.jar $ROOT/libs/shizuku-provider.jar $ROOT/libs/shizuku-shared.jar $ROOT/libs/shizuku-aidl.jar"
# build-tools 自带的 d8 在 Shizuku 的 AIDL jar 上会 internal error，优先用独立 R8 的 D8
if [ -f "$ROOT/tools/r8.jar" ]; then
    java -cp "$ROOT/tools/r8.jar" com.android.tools.r8.D8 \
        --lib "$PLATFORM_JAR" --min-api "$MIN_SDK" --output "$OUT/dex" \
        @"$OUT/classes.txt" $JARS
else
    "$BT/d8" --lib "$PLATFORM_JAR" --min-api "$MIN_SDK" --output "$OUT/dex" \
        @"$OUT/classes.txt" $JARS
fi

echo "==> [6/7] 打包 + zipalign"
cp "$OUT/base.apk" "$APK_UNSIGNED"
if command -v zip >/dev/null 2>&1; then
    (cd "$OUT/dex" && zip -q -X "$APK_UNSIGNED" classes.dex)
else
    (cd "$OUT/dex" && python3 -c "import zipfile,sys; zipfile.ZipFile(sys.argv[1],'a').write('classes.dex')" "$APK_UNSIGNED")
fi
"$BT/zipalign" -f -p 4 "$APK_UNSIGNED" "$APK_ALIGNED"

echo "==> [7/7] apksigner 签名"
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -v -keystore "$KEYSTORE" -storepass "$KS_PASS" -keypass "$KS_PASS" \
        -alias "$KS_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=MacDesk Debug, O=MacDesk, C=CN" >/dev/null 2>&1
    echo "    已生成调试签名: $KEYSTORE"
fi
"$BT/apksigner" sign \
    --ks "$KEYSTORE" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
    --ks-key-alias "$KS_ALIAS" --min-sdk-version "$MIN_SDK" \
    --out "$APK_FINAL" "$APK_ALIGNED"
"$BT/apksigner" verify --print-certs "$APK_FINAL" | head -3

echo
echo "构建完成: $APK_FINAL  ($(du -h "$APK_FINAL" | cut -f1))"

install_apk() {
    # 部分 ROM（小米/HyperOS 等）adb install 会报 INSTALL_FAILED_USER_RESTRICTED，
    # 退化为 push + pm install
    if ! adb install -r -d "$APK_FINAL" 2>&1 | grep -q "Success"; then
        echo "    adb install 失败，改用 push + pm install"
        adb push "$APK_FINAL" /data/local/tmp/macdesk.apk >/dev/null
        adb shell pm install -r -d --user 0 /data/local/tmp/macdesk.apk
    fi
}

case "${1:-}" in
  install)
    install_apk
    ;;
  run)
    install_apk
    adb shell am start -n "$APP_ID/.MainActivity" >/dev/null
    echo "已启动 $APP_ID"
    ;;
  logcat)
    adb logcat -v time -s AndroidRuntime:E MacDesk:V ActivityManager:I | grep -Ei "macwin|macdesk|androidruntime" || true
    ;;
  shot)
    adb exec-out screencap -p > "${2:-/tmp/macdesk.png}"
    echo "截图: ${2:-/tmp/macdesk.png}"
    ;;
esac
