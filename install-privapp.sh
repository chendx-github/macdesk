#!/usr/bin/env bash
# 把 MacDesk 装成 **priv-app 并用平台密钥签名**，从而获得虚拟屏托管第三方 App 所需的签名级权限。
# 需要：userdebug/eng 版本 + adb root + 可写 system（emulator 用 -writable-system 启动）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-$HOME/android-sdk}"
BT="$SDK/build-tools/37.0.0"
PK8="$ROOT/keys/platform/platform.pk8"
PEM="$ROOT/keys/platform/platform.x509.pem"
SRC="$ROOT/build/aligned.apk"          # build.sh 产出的已对齐、未签名包
OUT="$ROOT/build/macdesk-platform.apk"
DEST="/system/priv-app/MacDesk/MacDesk.apk"

[ -f "$PK8" ] || { echo "缺平台密钥：$PK8（AOSP build/target/product/security/platform.pk8）" >&2; exit 1; }
[ -f "$SRC" ] || { echo "先跑 ./build.sh" >&2; exit 1; }

echo "==> 平台签名"
"$BT/apksigner" sign --key "$PK8" --cert "$PEM" --min-sdk-version 26 \
    --out "$OUT" "$SRC"
"$BT/apksigner" verify --print-certs "$OUT" | head -2

echo "==> 准备可写 system"
adb root >/dev/null 2>&1 || true
sleep 1
adb remount >/dev/null 2>&1 || true

echo "==> 安装为 priv-app"
adb shell "rm -rf /system/priv-app/MacDesk"
adb shell "mkdir -p /system/priv-app/MacDesk"
adb push "$OUT" "$DEST" >/dev/null
adb shell "chmod 644 $DEST"
# priv-app 请求 signature|privileged 权限必须配白名单，否则 system_server 会崩（IllegalStateException 循环）
adb push "$ROOT/keys/platform/privapp-permissions-macdesk.xml" \
    "/system/etc/permissions/privapp-permissions-macdesk.xml" >/dev/null
adb shell pm uninstall com.macwin.app >/dev/null 2>&1 || true

echo "==> 重启使系统重新扫描系统应用"
adb reboot
sleep 20
adb wait-for-device
until [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do sleep 2; done

echo "==> 校验权限"
adb shell pm path com.macwin.app
adb shell dumpsys package com.macwin.app | grep -E "ADD_TRUSTED_DISPLAY|INTERNAL_SYSTEM_WINDOW|INJECT_EVENTS|ACTIVITY_EMBEDDING" | head -8
echo "完成：$OUT"
