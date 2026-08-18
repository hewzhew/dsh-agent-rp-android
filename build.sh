#!/usr/bin/env bash
# 本地技术验证构建：使用项目 Wrapper 构建 debug APK。
# 用法：./build.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

if [ ! -x "./gradlew" ]; then
    echo "项目 Gradle Wrapper 不可执行" >&2
    exit 1
fi

VERSION_NAME=$(sed -n 's/.*versionName "\([^"]*\)".*/\1/p' app/build.gradle | head -1)
VERSION_NAME=${VERSION_NAME:-0.0}
echo "==> 版本: ${VERSION_NAME}"

./gradlew --no-daemon :app:assembleRealDebug

APK="app/build/outputs/apk/real/debug/app-real-debug.apk"
if [ ! -f "$APK" ]; then
    echo "构建失败：未找到 $APK" >&2
    exit 1
fi

OUT="agent-rp-android-spike-arm64-v${VERSION_NAME}.apk"
cp "$APK" "$OUT"
echo "==> 原始产物: $ROOT/$APK"
echo "==> 版本命名: $ROOT/$OUT"
