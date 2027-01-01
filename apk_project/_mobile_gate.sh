#!/bin/bash
# 手机包版本闸门 —— 唯一实现（v37 评审 P1-08 随 build 152 (S6) 的共享文件一起进仓库）。
#
# 背景：本仓库在 v37 评审前用的是简化版 TV build.sh——开编前 rm -f 同时删掉
# 刚编好的手机包，之后才发现删了不该删的目标，并静默沿用仓库里预置的
# assets/mobile.apk 当输入，把**旧手机包**嵌进新 TV 包。闸门从这里挡住：
#   1) 手机包不存在              → fail（网页二维码会下载不到手机版）
#   2) 手机工程清单不存在        → fail（无法校验内嵌手机包版本 → 不能放行）
#   3) 手机包 versionCode ≠ 手机工程 Manifest versionCode → fail（拒绝内嵌旧手机包）
#   4) 全部通过 → 同步 手机包 → assets/mobile.apk（git tracked，签发前必须一致）
# 环境变量：PY（python 可执行）、BT（build-tools 目录）。
# 删除已移除：v16 P3-3 旧版本用于「编译开始前清掉上次产物」——那正是 P1-08 的根因。

mobile_gate_sync() {
  local proj="$1" outdir="$2" bt="${3:-C:/Android/build-tools/34.0.0}"
  local py="${PY:-python}"
  # build 165（v37 批次 E 构建统一）：手机包产物名可由 TVGUO_MOBILE_ARTIFACT 覆盖——
  # 发布仓默认 tvguo-castlist-mobile.apk，工作区默认 手机版.apk（脚本其余逐字一致）。
  local mob_pkg="$outdir/${TVGUO_MOBILE_ARTIFACT:-tvguo-castlist-mobile.apk}"
  local mob_man="$(dirname "$proj")/mobile_apk_project/AndroidManifest.xml"
  local probe mob_vc apk_vc

  mkdir -p "$proj/assets"

  if [ ! -f "$mob_pkg" ]; then
    echo "手机包缺失：$mob_pkg（网页二维码会下载不到手机版，拒绝继续）" >&2
    echo "请先：bash mobile_apk_project/build.sh，再：bash apk_project/build.sh" >&2
    exit 1
  fi
  if [ ! -f "$mob_man" ]; then
    echo "手机工程清单缺失：$mob_man（无法校验内嵌手机包版本，拒绝继续）" >&2
    echo "手机工程应在 apk_project 同级目录；若是有意移走，请同步修改 _mobile_gate.sh" >&2
    exit 1
  fi

  mob_vc="$(sed -n 's/.*android:versionCode="\([0-9][0-9]*\)".*/\1/p' "$mob_man" | head -n 1)"
  if [ -z "$mob_vc" ]; then
    echo "无法从手机工程清单读取 versionCode：$mob_man" >&2
    exit 1
  fi

  # aapt.exe 读不了含中文的路径（实测 Illegal byte sequence），先复制到纯 ASCII 临时名
  if command -v cygpath >/dev/null 2>&1; then
    probe="$(cygpath -m "${TMPDIR:-/tmp}")/tvguo_mobile_probe_$$.apk"
  else
    probe="/tmp/tvguo_mobile_probe_$$.apk"
  fi
  if ! cp "$mob_pkg" "$probe"; then
    echo "手机包探测副本失败：$mob_pkg" >&2
    exit 1
  fi
  apk_vc="$("$bt/aapt.exe" dump badging "$probe" 2>/dev/null | sed -n "s/^package:.*versionCode='\([0-9]*\)'.*/\1/p" | head -n 1)"
  "$py" -c "import os,sys; os.path.exists(sys.argv[1]) and os.remove(sys.argv[1])" "$probe"
  if [ -z "$apk_vc" ]; then
    echo "无法读取手机包 versionCode：$mob_pkg（aapt dump badging 失败）" >&2
    exit 1
  fi
  if [ "$mob_vc" != "$apk_vc" ]; then
    echo "手机包版本不一致：$mob_pkg versionCode=$apk_vc，手机工程 Manifest versionCode=$mob_vc" >&2
    echo "请先用 mobile_apk_project/build.sh 重编手机包，再编 TV 包" >&2
    exit 1
  fi
  echo "手机包版本闸门通过：versionCode=$apk_vc"

  if ! cp "$mob_pkg" "$proj/assets/mobile.apk"; then
    echo "同步手机包到 assets/mobile.apk 失败：$proj/assets/mobile.apk" >&2
    exit 1
  fi
}
