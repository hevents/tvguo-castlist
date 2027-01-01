#!/bin/bash
# 成套发布 —— 先编手机版 → 再编 TV 版（内嵌新手机包）
# → 校验 TV 内嵌 mobile.apk 与暂存目录手机包 md5 一致 → 全部成功才一次性原子替换
# 根目录产物。中途任何一步失败：恢复原有 tvguo-castlist-*.apk，绝不留下
# 「新手机包 + 旧/坏 TV 包」的不配套产物。
# 单独编译仍可直接跑两个子工程的 build.sh（OUT_DIR 缺省即原行为）。
#
# build 165（v37 批次 E / 闭环 v35 N-1）：工作区与发布仓共用同一份通用实现——
#   暂存/构建目录走 ${TMPDIR:-/tmp}（不再写死 D:/...），Python / SDK / JDK 走环境变量或 PATH；
#   两边唯一差异 = 根目录产物默认文件名（TVGUO_TV_ARTIFACT / TVGUO_MOBILE_ARTIFACT，可由环境变量覆盖）。
#
# build 152 (S3): ERR trap 覆盖发布阶段；同目录临时名 + mv 原子替换；
# build 157（v37 P1-08）进仓库：原来仓库只有两个单编脚本、rm -f 会删掉本轮手机产物,
# 现在改为「暂存目录 + 闸门 + 内嵌哈希校验」，与本文件同一套链路。
set -e

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cygpath -m "$ROOT")"
PY="${TVGUO_PYTHON:-}"
if [ -z "$PY" ]; then
  if command -v python3 >/dev/null 2>&1; then PY="$(command -v python3)"
  elif command -v python  >/dev/null 2>&1; then PY="$(command -v python)"
  else echo "找不到 Python 3，请设置 TVGUO_PYTHON" >&2; exit 1; fi
fi
# 暂存目录用纯 ASCII 路径：aapt2 / 命令行参数对中文路径敏感
if command -v cygpath >/dev/null 2>&1; then
  STAGE="$(cygpath -m "${TMPDIR:-/tmp}")/tvguo_release_stage"
else
  STAGE="/tmp/tvguo_release_stage"
fi
"$PY" - "$STAGE" <<'PYEOF'
import shutil, sys
shutil.rmtree(sys.argv[1], ignore_errors=True)
PYEOF
mkdir -p "$STAGE"

TV_ART="${TVGUO_TV_ARTIFACT:-tvguo-castlist-tv.apk}"
MOB_ART="${TVGUO_MOBILE_ARTIFACT:-tvguo-castlist-mobile.apk}"
export TVGUO_TV_ARTIFACT="$TV_ART" TVGUO_MOBILE_ARTIFACT="$MOB_ART"
export TV_ART MOB_ART

# 记录旧产物，失败时回滚（只恢复存在的文件，不删用户可能新增的东西）
for f in "$TV_ART" "$MOB_ART"; do
  if [ -f "$ROOT/$f" ]; then cp "$ROOT/$f" "$STAGE/old_$f"; fi
done

build152_atomic_install() {
  # $1=源文件  $2=目标文件：先 cp 到同目录临时名，再 mv 覆盖（同分区 rename，原子）
  local src="$1" dst="$2" tmp="$2.new.$$"
  if ! cp "$src" "$tmp"; then return 1; fi
  if ! mv -f "$tmp" "$dst"; then
    "$PY" -c "import os,sys; os.path.exists(sys.argv[1]) and os.remove(sys.argv[1])" "$tmp"
    return 1
  fi
  return 0
}

build152_restore_old() {
  for f in "$TV_ART" "$MOB_ART"; do
    if [ -f "$STAGE/old_$f" ]; then build152_atomic_install "$STAGE/old_$f" "$ROOT/$f"; fi
  done
  for f in "$TV_ART" "$MOB_ART"; do
    for t in "$ROOT/$f.new."*; do
      if [ -f "$t" ]; then
        "$PY" -c "import os,sys; os.path.exists(sys.argv[1]) and os.remove(sys.argv[1])" "$t"
      fi
    done
  done
}

build152_on_err() {
  local rc=$?
  trap - ERR
  set +e
  if [ "$B152_RELEASED" -eq 0 ]; then
    build152_restore_old
    echo "RELEASE_FAILED: 构建/发布失败（exit=$rc），已回滚根目录产物（保留原 APK）" >&2
  else
    echo "RELEASE_WARN: 发布已完成但收尾步骤失败（exit=$rc），产物不回滚" >&2
  fi
  exit $rc
}
trap build152_on_err ERR
B152_RELEASED=0

echo "=== [0/5] 清单安全校验（<uses-sdk> 与 BootReceiver 权限门禁） ==="
# 工作区会顺带校验发布副本（github_release/tvguo-castlist/...，存在才查）；发布仓自身布局下只查第一项
for mf in "$ROOT/apk_project/AndroidManifest.xml" \
          "$ROOT/github_release/tvguo-castlist/apk_project/AndroidManifest.xml"; do
  if [ ! -f "$mf" ]; then continue; fi
  if ! grep -q '<uses-sdk' "$mf"; then
    echo "RELEASE_FAILED: 缺少 <uses-sdk>（targetSdk 会退化）—— $mf"; exit 1
  fi
  if ! grep -q 'android.permission.INTERACT_ACROSS_USERS_FULL' "$mf"; then
    echo "RELEASE_FAILED: BootReceiver 缺少 INTERACT_ACROSS_USERS_FULL 门禁 —— $mf"; exit 1
  fi
done

echo "=== [1/5] 编译手机版（输出到暂存目录 $STAGE） ==="
if ! OUT_DIR="$STAGE" bash "$ROOT/mobile_apk_project/build.sh"; then
  build152_restore_old; echo "RELEASE_FAILED: mobile build"; exit 1
fi

echo "=== [2/5] 编译 TV 版（读暂存目录的新手机包；versionCode 闸门在同 build.sh 内） ==="
if ! OUT_DIR="$STAGE" bash "$ROOT/apk_project/build.sh"; then
  build152_restore_old; echo "RELEASE_FAILED: tv build"; exit 1
fi

echo "=== [3/5] 校验 TV 内嵌包 == 暂存手机包 ==="
if ! STAGE="$STAGE" "$PY" - <<'PYEOF'
import os, sys, zipfile, hashlib
stage = os.environ['STAGE']
tv = os.path.join(stage, os.environ['TV_ART'])
mb = os.path.join(stage, os.environ['MOB_ART'])
z = zipfile.ZipFile(tv)
names = [n for n in z.namelist() if n.endswith('mobile.apk')]
if len(names) != 1:
    print('embedded mobile.apk count =', len(names)); sys.exit(1)
a = hashlib.md5(z.read(names[0])).hexdigest()
b = hashlib.md5(open(mb, 'rb').read()).hexdigest()
print('embedded:', a, ' disk:', b)
if a != b:
    print('MISMATCH: embedded mobile.apk != ' + os.environ['MOB_ART']); sys.exit(1)
PYEOF
then
  build152_restore_old; echo "RELEASE_FAILED: embedded hash mismatch"; exit 1
fi

echo "=== [4/5] 一次性发布到仓库根目录（原子替换） ==="
build152_atomic_install "$STAGE/$MOB_ART" "$ROOT/$MOB_ART"
build152_atomic_install "$STAGE/$TV_ART" "$ROOT/$TV_ART"
B152_RELEASED=1
"$PY" - "$STAGE" <<'PYEOF'
import shutil, sys
shutil.rmtree(sys.argv[1], ignore_errors=True)
PYEOF

echo "=== [5/5] 产物摘要 ==="
"$PY" - <<'PYEOF'
import hashlib, os
for p in [os.environ['TV_ART'], os.environ['MOB_ART']]:
    if not os.path.isfile(p):
        print('MISSING: ' + p); raise SystemExit(1)
    print(hashlib.md5(open(p, 'rb').read()).hexdigest() + '  ' + p)
PYEOF
echo "RELEASE_OK"
