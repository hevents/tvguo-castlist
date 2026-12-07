#!/bin/bash
# 纯命令行编译「电视果播放列表 手机版」APK（无需 Gradle / Android Studio）
# 运行环境：Windows + Git Bash(MSYS2) + JDK 17 + Android SDK(build-tools 34.0.0 / android-34) + Python 3
# 可覆盖的环境变量：ANDROID_HOME / JAVA_HOME / TVGUO_BUILD_DIR / TVGUO_PYTHON / TVGUO_KEYSTORE
# 产物：仓库根目录 tvguo-castlist-mobile.apk
# 注意：改了手机版后必须再跑一次 apk_project/build.sh，TV 版才会同步到 assets/mobile.apk
set -e

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-C:/Android}}"
BT="$SDK/build-tools/34.0.0"
AJAR="$SDK/platforms/android-34/android.jar"

PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJ="$(cygpath -m "$PROJ")"
OUT="$(dirname "$PROJ")/tvguo-castlist-mobile.apk"

PY="${TVGUO_PYTHON:-}"
if [ -z "$PY" ]; then
  if command -v python3 >/dev/null 2>&1; then PY="$(command -v python3)"
  elif command -v python  >/dev/null 2>&1; then PY="$(command -v python)"
  else echo "找不到 Python 3，请设置 TVGUO_PYTHON" >&2; exit 1; fi
fi

if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/javac.exe" ]; then
  JAVAC="$JAVA_HOME/bin/javac.exe"; JAVA="$JAVA_HOME/bin/java.exe"
elif [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVAC="$JAVA_HOME/bin/javac"; JAVA="$JAVA_HOME/bin/java"
else
  JAVAC="javac"; JAVA="java"
fi

# CR-14: 签名口令改为从环境变量读取，默认值仍是 123456 —— 不设变量时行为与旧脚本完全一致，
#         已有 keystore 不受影响，签名结果不变（覆盖安装照常可用）。
KS_PASS="${TVGUO_KS_PASS:-123456}"

# HHZ.3 F3: TVGUO_BUILD_DIR 只当**父目录**，实际构建目录固定为它下面的 tvguo_mobile_build，
# 且只清理这个子目录（旧实现会 rmtree 整个 "$TVGUO_BUILD_DIR-mobile"）。
if [ -n "$TVGUO_BUILD_DIR" ]; then
  BUILD_PARENT="$TVGUO_BUILD_DIR"
elif command -v cygpath >/dev/null 2>&1; then
  BUILD_PARENT="$(cygpath -m "${TMPDIR:-/tmp}")"
else
  BUILD_PARENT="/tmp"
fi
SRC="$BUILD_PARENT/tvguo_mobile_build"
MARKER="$SRC/.tvguo_build_marker"

# 哨兵校验：只清理本脚本自己创建过的目录
if [ -d "$SRC" ] && [ ! -f "$MARKER" ]; then
  echo "安全检查失败：$SRC 存在但没有 $MARKER，不是本脚本创建的构建目录，拒绝清理" >&2
  exit 1
fi

"$PY" -c "import shutil,sys; shutil.rmtree(sys.argv[1], ignore_errors=True)" "$SRC"
mkdir -p "$SRC/gen" "$SRC/classes" "$SRC/dex" "$SRC/res"
: > "$MARKER"
cp -r "$PROJ/src" "$SRC/"
cp "$PROJ/AndroidManifest.xml" "$SRC/"
if [ -d "$PROJ/res" ]; then cp -r "$PROJ/res/." "$SRC/res/"; fi

echo "=== [1/6] aapt2 compile + link ==="
"$BT/aapt2.exe" compile --dir "$SRC/res" -o "$SRC/res.zip"
"$BT/aapt2.exe" link -I "$AJAR" \
    --manifest "$SRC/AndroidManifest.xml" \
    -o "$SRC/base.apk" --java "$SRC/gen" \
    --min-sdk-version 21 --target-sdk-version 30 \
    "$SRC/res.zip"

echo "=== [2/6] javac ==="
find "$SRC/src" "$SRC/gen" -name "*.java" 2>/dev/null \
  | while IFS= read -r f; do cygpath -m "$f"; done > "$SRC/sources.txt"
"$JAVAC" -source 8 -target 8 -encoding UTF-8 \
    -bootclasspath "$AJAR" -cp "$AJAR" \
    -d "$SRC/classes" "@$SRC/sources.txt"

echo "=== [3/6] d8 ==="
find "$SRC/classes" -name "*.class" \
  | while IFS= read -r f; do cygpath -m "$f"; done > "$SRC/classlist.txt"
"$JAVA" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --lib "$AJAR" --min-api 21 \
    --output "$SRC/dex" "@$SRC/classlist.txt"

echo "=== [4/6] 写入 classes.dex ==="
"$PY" -c "
import zipfile, os, sys
root = sys.argv[1]
base = root + '/base.apk'
dex  = root + '/dex/classes.dex'
with zipfile.ZipFile(base, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
print('dex added, apk size =', os.path.getsize(base))
" "$SRC"

echo "=== [5/6] zipalign ==="
"$BT/zipalign.exe" -f -p 4 "$SRC/base.apk" "$SRC/aligned.apk"

echo "=== [6/6] 签名 ==="
KEY="${TVGUO_KEYSTORE:-$PROJ/mobile.jks}"
if [ ! -f "$KEY" ]; then
  keytool -genkeypair -keystore "$KEY" \
    -storepass "$KS_PASS" -keypass "$KS_PASS" -alias castmobile \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=CastMobile, OU=DIY, O=Home, L=Home, ST=Home, C=CN" 2>/dev/null
fi
"$JAVA" -jar "$BT/lib/apksigner.jar" sign \
    --ks "$KEY" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
    --out "$SRC/mobile.apk" "$SRC/aligned.apk"

echo "=== 校验签名 ==="
"$JAVA" -jar "$BT/lib/apksigner.jar" verify --verbose "$SRC/mobile.apk"

echo "=== 复制到仓库根目录 ==="
cp "$SRC/mobile.apk" "$OUT"
ls -la "$OUT"
echo "BUILD_OK"
