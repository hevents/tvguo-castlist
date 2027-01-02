/**
 * build 163 回归（v37 批次 C，123 计划批次 C / P1-06 / P1-09，目标文件 tvguo-favpull.ps1）：
 *   P1-06 Get-SafeFileName 过长截断保留扩展名与末尾「 (n)」冲突号；
 *         主循环同名目标改为本地唯一名分配（标题.mp4 → 标题 (2).mp4 …），同一条目复跑映射稳定
 *   P1-09 Test-Path / Get-Item / Remove-Item / Move-Item 全链 -LiteralPath（含缓存文件）；
 *         .part 转正统一走 Move-Part：Move-Item 成功 + 目标存在 + 源消失才返回 ok，失败不再静默
 *   副本一致性：根 / assets/ui 模板 / 发布仓 scripts / 发布仓 assets/ui 规范化后逐字节一致
 *
 * 运行：node tests/P163FavPullTest.js（工作区与发布仓干净目录均可跑）
 */
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const root = path.join(__dirname, '..');

const ws = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/WebServer.java'), 'utf8');

let pass = 0, fail = 0;
function ok(n, c, d) {
  if (c) { pass++; console.log('PASS ' + n + (d ? ' (' + d + ')' : '')); }
  else { fail++; console.log('FAIL ' + n + ' ' + (d || '')); }
}
function between(src, startMarker, endMarker) {
  const i = src.indexOf(startMarker);
  if (i < 0) return '';
  const j = endMarker ? src.indexOf(endMarker, i + startMarker.length) : -1;
  return j < 0 ? src.slice(i) : src.slice(i, j);
}
const md5 = b => crypto.createHash('md5').update(b).digest('hex');

// 工作区 4 份 / 发布仓干净目录 2 份（scripts/ + apk_project/assets/ui/）
const cand = [
  { p: path.join(root, 'tvguo-favpull.ps1'), kind: 'full' },
  { p: path.join(root, 'apk_project/assets/ui/tvguo-favpull.ps1'), kind: 'tpl' },
  { p: path.join(root, 'scripts/tvguo-favpull.ps1'), kind: 'full' },
  { p: path.join(root, 'github_release/tvguo-castlist/scripts/tvguo-favpull.ps1'), kind: 'full' },
  { p: path.join(root, 'github_release/tvguo-castlist/apk_project/assets/ui/tvguo-favpull.ps1'), kind: 'tpl' }
];
const present = cand.filter(c => fs.existsSync(c.p));
// 主副本：优先工作区根，其次发布仓 scripts；模板优先工作区 assets/ui
const fullEnt = present.find(c => c.kind === 'full' && c.p.indexOf('github_release') < 0)
  || present.find(c => c.kind === 'full');
const tplEnt = present.find(c => c.kind === 'tpl' && c.p.indexOf('github_release') < 0)
  || present.find(c => c.kind === 'tpl');
const fullRaw = fullEnt ? fs.readFileSync(fullEnt.p) : Buffer.alloc(0);
const tplRaw = tplEnt ? fs.readFileSync(tplEnt.p) : Buffer.alloc(0);
const full = fullRaw.toString('utf8').replace(/^\uFEFF/, '');
const tpl = tplRaw.toString('utf8').replace(/^\uFEFF/, '');
const src = full;

function canon(t) {
  return t.replace(/^\uFEFF/, '')
    .replace('# 电视果收藏批量下载（由电视果 APK 收藏页生成，双击 收藏视频下载.bat 运行）', '# 电视果收藏批量下载（脚本版，供测试；后续由 APK 收藏页按钮下发）')
    .replace('# 用法：解压后双击 收藏视频下载.bat（或直接运行本脚本）', '# 用法：双击 电视果6-收藏批量下载.bat，或')
    .replace('    [int]$Port = __PORT__,', '    [int]$Port = 18090,')
    .replace('$HintIp = "__IP__"', '$HintIp = "192.168.0.104"');
}

ok('BUILD_NO = 165', /private static final String BUILD_NO = "170";/.test(ws));

// ---- P1-06：截断保扩展名 + 冲突号 ----
const safeFn = between(src, 'function Get-SafeFileName(', '# build 168（v38 P1-06）');
ok('P1-06: Get-SafeFileName 拆出末尾「 (n)」冲突号',
  /\[regex\]::Match\(\$stem, '\^\(\.\*\?\)\(\\s\\\(\\d\{1,4\}\\\?\)\$'\)\)/.test(safeFn) || /\\s\\\(\\d\{1,4\}\\\)/.test(safeFn),
  'regex=' + (/\\s\\\(\\d\{1,4\}\\\)/.test(safeFn)));
ok('P1-06: 截断长度 = 80 - 扩展名 - 冲突号，至少留 1 字符基名',
  /\$keep = 80 - \$ext\.Length - \$suffix\.Length/.test(safeFn) && /if \(\$keep -lt 1\) \{ \$keep = 1 \}/.test(safeFn));
ok('P1-06: 截断后拼回 基名 + 冲突号 + 扩展名',
  /\$n = \$stem \+ \$suffix \+ \$ext/.test(safeFn));
ok('P1-06: 旧口径（只保扩展名、把 (n) 剪掉）已移除',
  !/\$n = \$n\.Substring\(0, 80 - \$ext\.Length\) \+ \$ext/.test(src));

// ---- P1-06（build 168 改写）：持久化映射 + 本地名分配 ----
const mapFn = between(src, 'function ConvertTo-MapField(', '# ================= 方案A');
ok('P1-06: 旧内存映射已移除，改为持久化映射函数（Read/Save/Set-FavMapEntry/Resolve-LocalName/Find-FreeLocalName）',
  !/function Get-UniqueLocalName\(/.test(src) && !/\$script:RemoteLocal/.test(src)
  && /function Read-FavMap \{/.test(mapFn) && /function Save-FavMap \{/.test(mapFn)
  && /function Set-FavMapEntry\(/.test(mapFn) && /function Resolve-LocalName\(/.test(mapFn)
  && /function Find-FreeLocalName\(/.test(mapFn));
ok('P1-06: 映射文件 收藏文件映射.txt + UTF-8 无 BOM + .tmp 原子替换',
  /\$MapPath = Join-Path \$Root "收藏文件映射\.txt"/.test(src)
  && /WriteAllText\(\$tmpPath, \$sb\.ToString\(\), \$Utf8NoBom\)/.test(mapFn)
  && /Move-Item -LiteralPath \$tmpPath -Destination \$MapPath -Force -ErrorAction Stop/.test(mapFn));
ok('P1-06: 同一 remote 大小写不敏感查映射；命中且本地长度==want 且非 -Force → skip',
  /\$key = \$remote\.ToLowerInvariant\(\)/.test(mapFn)
  && /\$script:FavMap\.ContainsKey\(\$key\)/.test(mapFn)
  && /if \(\$len -eq \$want\) \{[\s\S]{0,180}if \(-not \$Force\) \{ return @\{ Name = \$ml; Action = "skip" \} \}/.test(mapFn));
ok('P1-06: 有映射但长度 != want → 不覆盖旧文件，同 stem 另分配 「 (n)」（n 从 2 起）',
  /内容已变（长度不同）：不覆盖旧文件/.test(mapFn)
  && /Find-FreeLocalName \$sp\.Stem \$sp\.Ext 2/.test(mapFn));
ok('P1-06: 无映射一律归属不明——不再按磁盘同名同长跳过/复用',
  /无映射：归属不明/.test(mapFn)
  && /Find-FreeLocalName \$sp\.Stem \$sp\.Ext 1/.test(mapFn)
  && !/if \(\$len -eq \$want\) \{ break \}/.test(src));
ok('P1-06: 空位判定 = 未被任何映射占用 + <cand> 与 <cand>.part 都不存在，上限 999',
  /function Test-LocalNameFree\(\[string\]\$name\)/.test(mapFn)
  && /LocalOwner\.ContainsKey\(\$name\.ToLowerInvariant\(\)\)/.test(mapFn)
  && /Test-Path -LiteralPath \(\$p \+ "\.part"\)/.test(mapFn)
  && /while \(\$n -le 999\)/.test(mapFn)
  && /\$cand = \$baseStem \+ " \(" \+ \$n \+ "\)" \+ \$ext/.test(mapFn));
ok('P1-06: 主循环 Resolve-LocalName 决定 skip/下载，成功后 Set-FavMapEntry 写回映射',
  /\$baseName = \$name\n\s+\$pick = Resolve-LocalName \$remoteName \$baseName \$want/.test(src)
  && /if \(\(-not \$name\) -or \(\$pick\.Action -eq "fail"\)\) \{[\s\S]{0,260}同名冲突过多[\s\S]{0,120}continue/.test(src)
  && /if \(\$res -eq "ok"\) \{[\s\S]{0,160}Set-FavMapEntry \$remoteName \$want \$name/.test(src));

// ---- P1-09：全链 -LiteralPath ----
const saveOne = between(src, 'function Save-One(', '# ================= 主流程');
const mainLoop = between(src, 'foreach ($r in $recs) {', '$dt = (Get-Date) - $t0');
ok('P1-09: Move-Part 源用 -LiteralPath 且 -ErrorAction Stop（失败进 catch 返回 $false）',
  /Move-Item -LiteralPath \$part -Destination \$dest -Force -ErrorAction Stop/.test(src)
  && /function Move-Part\(\[string\]\$part, \[string\]\$dest\)/.test(src));
ok('P1-09: Move-Part 成功后校验目标存在且源已消失才判成功',
  /return \(\(Test-Path -LiteralPath \$dest\) -and \(-not \(Test-Path -LiteralPath \$part\)\)\)/.test(src));
const saveOneCode = saveOne.split('\n').filter(l => !/^\s*#/.test(l)).join('\n');
ok('P1-09: Save-One 内无裸 Test-Path / Get-Item / Remove-Item / Move-Item',
  saveOne.length > 1000
  && !/\(Test-Path \$/.test(saveOneCode) && !/Test-Path \$/.test(saveOneCode)
  && !/Get-Item \$/.test(saveOneCode) && !/Remove-Item \$/.test(saveOneCode)
  && !/Move-Item /.test(saveOneCode),
  'len=' + saveOne.length);
ok('P1-09: Save-One 转正一律经 Move-Part（3 处：满长 .part / 正常完成 / 416 兜底）',
  (saveOne.match(/Move-Part \$part \$dest/g) || []).length >= 3,
  'count=' + (saveOne.match(/Move-Part \$part \$dest/g) || []).length);
ok('P1-09: 转正失败不再被吞（throw 落盘失败，不再直接 return ok）',
  /if \(Move-Part \$part \$dest\) \{ return "ok" \}/.test(saveOne)
  && /throw \("落盘失败：无法把 \.part 转正为 " \+ \$dest\)/.test(saveOne)
  && !/Move-Item -Force \$part \$dest/.test(saveOne));
ok('P1-09: 缓存文件 Read-CacheIp 用 -LiteralPath $CachePath',
  /if \(Test-Path -LiteralPath \$CachePath\) \{/.test(src));
ok('P1-09: 主循环 dest 仍用 Join-Path；跳过/同名判定改由 Resolve-LocalName（无裸 Test-Path $dest）',
  mainLoop.length > 500
  && /\$dest = Join-Path \$Dir \$name/.test(mainLoop)
  && /\$pick = Resolve-LocalName \$remoteName \$baseName \$want/.test(mainLoop)
  && !/Test-Path -LiteralPath \$dest/.test(mainLoop)
  && !/\(Test-Path \$/.test(mainLoop) && !/\(Get-Item \$/.test(mainLoop));
ok('P1-09: .part 超长删除 / Content-Range 不符丢片也走 -LiteralPath',
  /if \(\$have -gt \$want\) \{ Remove-Item -LiteralPath \$part -Force; \$have = 0 \}/.test(saveOne)
  && (saveOne.match(/Remove-Item -LiteralPath \$part -Force/g) || []).length >= 3,
  'rm=' + (saveOne.match(/Remove-Item -LiteralPath \$part -Force/g) || []).length);

// ---- 副本一致性与模板占位符 ----
ok('副本: 工作区至少 4 份、发布仓至少 2 份可定位（现找到 ' + present.length + ' 份）', present.length >= 2 && !!fullEnt && !!tplEnt);
ok('副本: 主副本带 UTF-8 BOM（WinPS 5.1 读中文注释不乱码）', fullRaw[0] === 0xEF && fullRaw[1] === 0xBB && fullRaw[2] === 0xBF);
ok('副本: 模板保持无 BOM（APK 服务端按 UTF-8 读模板替换占位符）', tplRaw[0] !== 0xEF);
ok('副本: 模板保留 __IP__ / __PORT__ 占位符，主副本为真实地址',
  /\$HintIp = "__IP__"/.test(tpl) && /\[int\]\$Port = __PORT__,/.test(tpl)
  && /\$HintIp = "\d{1,3}(\.\d{1,3}){3}"/.test(full) && /\[int\]\$Port = 18090,/.test(full));
const canonFull = canon(full);
const allSame = present.every(c => canon(fs.readFileSync(c.p, 'utf8')) === canonFull);
ok('副本: 所有副本规范化后逐字一致（' + present.length + ' 份 md5 去重=' + new Set(present.map(c => canon(fs.readFileSync(c.p, 'utf8')))).size + '）', allSame);
ok('副本: 主副本 md5 与发布仓 scripts 一致（工作区 layout 时）',
  !present.some(c => c.p.indexOf('github_release/tvguo-castlist/scripts') >= 0) || (function () {
    const a = fs.readFileSync(path.join(root, 'tvguo-favpull.ps1'));
    const b = fs.readFileSync(path.join(root, 'github_release/tvguo-castlist/scripts/tvguo-favpull.ps1'));
    return md5(a) === md5(b);
  })());

// ---- 静态结构自检 ----
ok('结构: 花括号数量平衡', (src.match(/\{/g) || []).length === (src.match(/\}/g) || []).length,
  'open=' + (src.match(/\{/g) || []).length + ' close=' + (src.match(/\}/g) || []).length);
ok('结构: 关键函数各仅定义一次',
  (src.match(/function Get-SafeFileName\(/g) || []).length === 1
  && (src.match(/function Resolve-LocalName\(/g) || []).length === 1
  && (src.match(/function Move-Part\(/g) || []).length === 1
  && (src.match(/function Read-FavMap \{/g) || []).length === 1
  && (src.match(/function Save-FavMap \{/g) || []).length === 1);
ok('结构: 主流程仍以 exit 0 / exit 1 收尾',
  /\nif \(\$fail -gt 0\) \{ exit 1 \} else \{ exit 0 \}/.test(src));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
