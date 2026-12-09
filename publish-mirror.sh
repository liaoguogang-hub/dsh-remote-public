#!/usr/bin/env bash
# Publish the public APK to the mirror the app falls back to.
#
# Why this exists: the app checks for updates through api.github.com, but the download goes to
# github.com and then objects.githubusercontent.com -- both of which time out from mainland
# China often enough that "检查更新" would find a release and then fail to fetch it. The mirror
# carries the same bytes; the app still verifies SHA-256, so this is reachability, not trust.
#
# GitHub Releases stays the source of truth: the version, the digest and the versionCode marker
# all come from there. This script only copies the already-built APK.
#
# Usage:
#   ./publish-mirror.sh                 # uses the version declared in app/build.gradle.kts
#   ./publish-mirror.sh --no-build      # skip assembleRelease, publish dist/ as-is
#
# Prereq: ~/.ssh/tencent_lh, and sudo -n on the server (same as the self-use publish script).

set -euo pipefail

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$REPO_DIR"

SSH_KEY="$HOME/.ssh/tencent_lh"
REMOTE="ubuntu@43.143.76.55"
REMOTE_DIR="/srv/apk-dist/public"
PUBLIC_BASE="https://43.143.76.55:8443/apk/public"
SSH=(ssh -i "$SSH_KEY" -o BatchMode=yes -o ConnectTimeout=20)
SCP=(scp -i "$SSH_KEY" -o BatchMode=yes -o ConnectTimeout=20)

# gradlew.bat needs a WINDOWS path; a POSIX path silently produces no output at all.
export JAVA_HOME="C:\\Program Files\\Microsoft\\jdk-17.0.19.10-hotspot"

VERSION="$(grep -E '^val appVersion = ' app/build.gradle.kts | head -1 | sed -E 's/.*"([^"]+)".*/\1/')"
CODE="$(grep -E '^val appVersionCode = ' app/build.gradle.kts | head -1 | sed -E 's/[^0-9]*([0-9]+).*/\1/')"
[ -n "$VERSION" ] || { echo "无法从 app/build.gradle.kts 读出 appVersion"; exit 1; }

APK="dist/DSH-Remote-v${VERSION}.apk"

if [ "${1:-}" != "--no-build" ]; then
  echo "== 构建 =="
  ./gradlew.bat assembleRelease --offline
fi

[ -f "$APK" ] || { echo "找不到 $APK（先构建，或检查版本号）"; exit 1; }

echo "== 校验 =="
LOCAL_SHA="$(sha256sum "$APK" | awk '{print $1}')"
LOCAL_BYTES="$(stat -c %s "$APK" 2>/dev/null || stat -f %z "$APK")"
echo "  版本   : $VERSION (code $CODE)"
echo "  sha256 : $LOCAL_SHA"
echo "  大小   : $LOCAL_BYTES"

echo "== 上传 =="
"${SCP[@]}" "$APK" "$REMOTE:/tmp/public-mirror.apk"
"${SSH[@]}" "$REMOTE" "sudo -n mkdir -p $REMOTE_DIR && sudo -n cp /tmp/public-mirror.apk $REMOTE_DIR/DSH-Remote-v${VERSION}.apk && sudo -n chmod 644 $REMOTE_DIR/DSH-Remote-v${VERSION}.apk"

echo "== 验证公网可下载 =="
URL="$PUBLIC_BASE/DSH-Remote-v${VERSION}.apk"
REMOTE_SHA=$(curl -sS -m 60 "$URL" | sha256sum | awk '{print $1}')
if [ "$REMOTE_SHA" != "$LOCAL_SHA" ]; then
  echo "失败：远端 sha256 $REMOTE_SHA != 本地 $LOCAL_SHA"
  exit 1
fi
echo "  ✓ $URL"
echo "  ✓ sha256 一致"

echo
echo "=== 镜像发布成功 ==="
echo "  直链 : $URL"
echo "  注意 : GitHub Release 仍是更新源；这个镜像只是 App 下载失败时的回退。"
