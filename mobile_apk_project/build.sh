#!/bin/bash
# 纯命令行编译「电视果投屏列表（手机版）」APK（无需 Gradle / Android Studio）
# 与 TV 版共用同一套 aapt2/javac/d8/apksigner 流程，独立包名与签名。
#
# 运行环境：Windows + Git Bash (MSYS2) + JDK 17（javac -source 8）
#         + Android SDK（build-tools 34.0.0、platform android-34）+ Python 3
# 可覆盖的环境变量：ANDROID_HOME（或 ANDROID_SDK_ROOT）/ JAVA_HOME / TVGUO_BUILD_DIR
#                 / TVGUO_PYTHON / TVGUO_KS_PASS / TVGUO_KEYSTORE / OUT_DIR
# 产物：仓库根目录 tvguo-castlist-mobile.apk（OUT_DIR 可重定向到暂存目录）
set -e

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-C:/Android}}"
BT="$SDK/build-tools/34.0.0"
AJAR="$SDK/platforms/android-34/android.jar"

# 路径自动探测；aapt2/javac/d8 是 Windows 程序，统一转 D:/ 风格
PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJ="$(cygpath -m "$PROJ")"
OUTDIR="${OUT_DIR:-$(dirname "$PROJ")}"
# build 165（v37 批次 E 构建统一）：产物名可由 TVGUO_MOBILE_ARTIFACT 覆盖（发布仓默认 tvguo-castlist-mobile.apk，工作区默认 手机版.apk）
OUT="$OUTDIR/${TVGUO_MOBILE_ARTIFACT:-tvguo-castlist-mobile.apk}"

# Python：优先 TVGUO_PYTHON，其次 PATH 上的 python3 / python
PY="${TVGUO_PYTHON:-}"
if [ -z "$PY" ]; then
  if command -v python3 >/dev/null 2>&1; then PY="$(command -v python3)"
  elif command -v python  >/dev/null 2>&1; then PY="$(command -v python)"
  else echo "找不到 Python 3，请设置 TVGUO_PYTHON" >&2; exit 1; fi
fi

# Java：优先 JAVA_HOME（Windows .exe 与非 Windows 各一套），其次 PATH
if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/javac.exe" ]; then
  JAVAC="$JAVA_HOME/bin/javac.exe"; JAVA="$JAVA_HOME/bin/java.exe"
elif [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVAC="$JAVA_HOME/bin/javac"; JAVA="$JAVA_HOME/bin/java"
else
  JAVAC="javac"; JAVA="java"
fi

# CR-14: 签名口令从环境变量读取，默认 123456（不设变量时行为与旧脚本一致，换机不改脚本）
KS_PASS="${TVGUO_KS_PASS:-123456}"
KEY="${TVGUO_KEYSTORE:-$PROJ/mobile.jks}"

# ---- 构建临时目录必须是纯 ASCII 路径（aapt2 --dir 读不了含中文的目录）----
# HHZ.3 F3: TVGUO_BUILD_DIR 只当**父目录**，实际构建目录固定为它下面的
# tvguo_mobile_build；且只清理这个子目录（误填项目根不会递归删掉整个仓库）。
if [ -n "$TVGUO_BUILD_DIR" ]; then
  BUILD_PARENT="$TVGUO_BUILD_DIR"
elif command -v cygpath >/dev/null 2>&1; then
  BUILD_PARENT="$(cygpath -m "${TMPDIR:-/tmp}")"
else
  BUILD_PARENT="/tmp"
fi
SRC="$BUILD_PARENT/tvguo_mobile_build"
MARKER="$SRC/.tvguo_build_marker"

# 哨兵校验：只清理本脚本自己创建过的目录，否则宁可报错也不删除
if [ -d "$SRC" ] && [ ! -f "$MARKER" ]; then
  echo "安全检查失败：$SRC 存在但没有 $MARKER，不是本脚本创建的构建目录，拒绝清理" >&2
  echo "请换一个 TVGUO_BUILD_DIR，或手动删除该目录后重试" >&2
  exit 1
fi
"$PY" -c "import shutil,sys; shutil.rmtree(sys.argv[1], ignore_errors=True)" "$SRC"
mkdir -p "$SRC/gen" "$SRC/classes" "$SRC/dex" "$SRC/res"
: > "$MARKER"
cp -r "$PROJ/src" "$SRC/"
cp "$PROJ/AndroidManifest.xml" "$SRC/"
if [ -d "$PROJ/res" ]; then cp -r "$PROJ/res/." "$SRC/res/"; fi

echo "=== [1/6] aapt2 compile + link ==="
# aapt2 是两阶段工具：link 没有 -S 选项（那是旧 aapt1 的），
# 必须先 compile 把 res 编成 .flat 压缩包，再把 zip 作为位置参数传给 link。
# $SRC/res 是纯 ASCII 临时目录，aapt2 读不了含中文的仓库工作区。
"$BT/aapt2.exe" compile --dir "$SRC/res" -o "$SRC/res.zip"
"$BT/aapt2.exe" link -I "$AJAR" \
    --manifest "$SRC/AndroidManifest.xml" \
    -o "$SRC/base.apk" --java "$SRC/gen" \
    --min-sdk-version 21 --target-sdk-version 30 \
    "$SRC/res.zip"

echo "=== [2/6] javac（源清单逐个 cygpath -m，不限盘符） ==="
{
  find "$SRC/src" -name '*.java' | while IFS= read -r f; do cygpath -m "$f"; done
  [ -d "$SRC/gen" ] && find "$SRC/gen" -name '*.java' | while IFS= read -r f; do cygpath -m "$f"; done
} > "$SRC/sources.txt"
"$JAVAC" -source 8 -target 8 -encoding UTF-8 \
    -bootclasspath "$AJAR" -cp "$AJAR" \
    -d "$SRC/classes" "@$SRC/sources.txt"

echo "=== [3/6] d8 ==="
find "$SRC/classes" -name '*.class' | while IFS= read -r f; do cygpath -m "$f"; done > "$SRC/classlist.txt"
"$JAVA" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --lib "$AJAR" --min-api 21 \
    --output "$SRC/dex" "@$SRC/classlist.txt"

echo "=== [4/6] 把 classes.dex 写入 APK ==="
"$PY" - "$SRC" <<'PYEOF'
import zipfile, os, sys
src = sys.argv[1]
base = os.path.join(src, 'base.apk')
dex  = os.path.join(src, 'dex', 'classes.dex')
with zipfile.ZipFile(base, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
print('dex added, apk size =', os.path.getsize(base))
PYEOF

echo "=== [5/6] zipalign 对齐 ==="
"$BT/zipalign.exe" -f -p 4 "$SRC/base.apk" "$SRC/aligned.apk"

echo "=== [6/6] 生成签名密钥并 apksigner 签名 ==="
# 密钥不进仓库（.gitignore 已拦）；首次构建自动生成，之后固定复用，覆盖安装才有效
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

echo "=== 复制到 $OUT（同目录临时名 + mv 原子替换） ==="
tmp="$OUT.new.$$"
cp "$SRC/mobile.apk" "$tmp"
if ! mv -f "$tmp" "$OUT"; then
  "$PY" -c "import os,sys; os.path.exists(sys.argv[1]) and os.remove(sys.argv[1])" "$tmp"
  echo "发布失败：无法替换 $OUT" >&2; exit 1
fi
ls -la "$OUT"
echo "BUILD_OK"
