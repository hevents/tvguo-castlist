/**
 * build 169 回归（v38 批次 D，131 §1.6 P1-07）：
 * partial 状态统一与标记写失败保守处理。
 *
 * 覆盖（源级断言；配套 tests/PartialMarkTest.java / tests/StoreIndexStateTest.java）：
 *   1) PartialMark 新增兜底标记 .partial2（markerName2/isMarker2/fileNameOf2，isMarker 同时认两种）；
 *   2) markPartial 返回 boolean：主标记失败 → .partial2 → 仍失败 partialForced 内存兜底；
 *      主标记被目录占位（exists()）视为成功并同步内存集合；
 *   3) isPartialNow / partialFileNames / scanDlDir / cleanupOrphanPartialMarkers / clearPartial
 *      统一口径：主/备标记 exists()（文件或目录均算）∪ partialForced ∪ 内存 job；
 *   4) isTransientFile / cleanupStaleParts / ensureSpace 通过 isMarker 覆盖 .partial2；
 *   5) manage.html 按 x.partial 隐藏电脑播放/电视播放/下载，给重试补全/提示，保留收藏/删除，
 *      列表签名包含 partial 位。
 *
 * 运行：node tests/P169PartialIndexTest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
function rd(p) { return fs.readFileSync(path.join(root, p), 'utf8'); }
const ws = rd('apk_project/src/com/tvguo/castlist/WebServer.java');
const pm = rd('apk_project/src/com/tvguo/castlist/PartialMark.java');
const mgr = rd('apk_project/assets/ui/manage.html');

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

ok('BUILD_NO = 169', /private static final String BUILD_NO = "170";/.test(ws));

// ---- 1) PartialMark 备标记纯函数 ----
ok('PartialMark 定义 SUFFIX2 = ".partial2"', /public static final String SUFFIX2 = "\.partial2";/.test(pm));
ok('PartialMark 提供 markerName2 / isMarker2 / fileNameOf2',
  /public static String markerName2\(String fileName\)/.test(pm)
  && /public static boolean isMarker2\(String name\)/.test(pm)
  && /public static String fileNameOf2\(String markerName\)/.test(pm));
ok('isMarker 同时认主/备标记', /return isMarker2\(name\) \|\| isPrimaryMarker\(name\);/.test(pm));
ok('fileNameOf 主标记优先、备标记走 fileNameOf2',
  /if \(isPrimaryMarker\(markerName\)\) \{[\s\S]{0,200}return fileNameOf2\(markerName\);/.test(pm));

// ---- 2) markPartial 返回 boolean + 兜底 + 内存集合 ----
ok('WebServer 声明 partialForced 内存兜底集合', /private final Set<String> partialForced = Collections\.synchronizedSet\(new HashSet<String>\(\)\);/.test(ws));
const mp = between(ws, 'private boolean markPartial(String fname) {', 'private void clearPartial(String fname) {');
ok('markPartial 签名返回 boolean', mp.length > 0 && /private boolean markPartial\(String fname\) \{/.test(ws));
ok('markPartial 主标记存在（文件或目录）视为成功并同步 partialForced',
  /if \(m\.exists\(\)\) \{[\s\S]{0,400}partialForced\.add\(base\);[\s\S]{0,120}return true;/.test(mp));
ok('markPartial 主标记创建失败后尝试第二个标记 markerName2',
  /PartialMark\.markerName2\(base\)/.test(mp));
ok('markPartial 两处都失败 → 加入 partialForced 并返回 false',
  /partialForced\.add\(base\);\s*\n\s*Log\.w\("CastList", "partial marker create failed, forced in-memory: " \+ base\);\s*\n\s*return false;/.test(mp));

// ---- 3) 清理与统一判定 ----
const cp = between(ws, 'private void clearPartial(String fname) {', '/** build 160（v37 P1-01）');
ok('clearPartial 同时清理主/备标记',
  /PartialMark\.markerName\(base\)/.test(cp) && /PartialMark\.markerName2\(base\)/.test(cp));
ok('clearPartial 删除失败保留拦截并告警', /if \(m1\.exists\(\) && !m1\.delete\(\)\) Log\.w\("CastList", "partial marker delete failed: "/.test(cp)
  && /if \(m2\.exists\(\) && !m2\.delete\(\)\) Log\.w\("CastList", "partial marker delete failed: "/.test(cp));
ok('clearPartial 仅两种标记都不存在时才移除 partialForced',
  /if \(!m1\.exists\(\) && !m2\.exists\(\)\) partialForced\.remove\(base\);/.test(cp));

const ipn = between(ws, 'private boolean isPartialNow(String fname) {', 'private void cleanupOrphanPartialMarkers() {');
ok('isPartialNow 先查 partialForced', /if \(partialForced\.contains\(base\)\) return true;/.test(ipn));
ok('isPartialNow 主/备标记用 exists()（不再要求 isFile）',
  /new File\(dlDir, PartialMark\.markerName\(base\)\)\.exists\(\)/.test(ipn)
  && /new File\(dlDir, PartialMark\.markerName2\(base\)\)\.exists\(\)/.test(ipn)
  && !/\.isFile\(\)/.test(ipn.slice(0, ipn.indexOf('for (Map.Entry'))));
ok('isPartialNow 仍合并内存 job status=partial', /"partial"\.equals\(snap\.optString\("status", ""\)\)/.test(ipn));

const pfn = between(ws, 'private Set<String> partialFileNames() {', 'private Set<String> jobPartialFileNames()');
ok('partialFileNames 合并 job ∪ partialForced', /names\.addAll\(partialForced\)/.test(pfn));
ok('partialFileNames 扫描主/备标记不要求标记是普通文件',
  /if \(!PartialMark\.isMarker\(n\)\) continue;/.test(pfn)
  && /new File\(dlDir, base\)\.isFile\(\)/.test(pfn)
  && !/if \(!f\.isFile\(\)\) continue;/.test(pfn));

const scan = between(ws, 'private DlScan scanDlDir() {', 'private JSONObject diskStatsJson(long total, long free, DlScan scan)');
ok('scanDlDir 不再整体跳过目录（f.isFile 只包住普通文件统计）',
  !/if \(!f\.isFile\(\)\) continue;/.test(scan)
  && /if \(f\.isFile\(\)\) \{[\s\S]{0,200}s\.fileSizes\.put\(n, len\);/.test(scan));
ok('scanDlDir 标记判断在普通文件分支之外且同时认主/备',
  /if \(PartialMark\.isMarker\(n\) \|\| PartialMark\.isMarker2\(n\)\) s\.partialMarkers\.add\(PartialMark\.fileNameOf\(n\)\);/.test(scan));
ok('scanDlDir 保留 retainAll(fileSizes) 过滤孤儿标记', /s\.partialMarkers\.retainAll\(s\.fileSizes\.keySet\(\)\);/.test(scan));

const orphan = between(ws, 'private void cleanupOrphanPartialMarkers() {', '/** build 122: /api/files 并发请求合并状态');
ok('cleanupOrphanPartialMarkers 不整体跳过目录且认 isMarker（主/备）',
  !/if \(!f\.isFile\(\)\) continue;/.test(orphan)
  && /if \(!PartialMark\.isMarker\(n\)\) continue;/.test(orphan)
  && /PartialMark\.fileNameOf\(n\)/.test(orphan));
ok('cleanupOrphanPartialMarkers 删除失败告警保留', /orphan partial marker delete failed/.test(orphan));

ok('isTransientFile 用 isMarker（自动覆盖 .partial2）', /if \(PartialMark\.isMarker\(name\)\) return true;/.test(between(ws, 'private static boolean isTransientFile(String name)', 'private static long parseContentRangeStart')));
ok('cleanupStaleParts 跳过 isMarker（主/备）', /if \(PartialMark\.isMarker\(n\)\) continue;/.test(between(ws, 'private void cleanupStaleParts() {', 'private final Object filesScanLock') || between(ws, 'private void cleanupStaleParts() {', 'private void recoverOldFiles')));
ok('ensureSpace 跳过 isMarker（主/备）', /if \(PartialMark\.isMarker\(f\.getName\(\)\)\) continue;/.test(between(ws, 'private synchronized SpaceCheck ensureSpaceEx(long required, File exclude, long reserveOverride, JSONObject cancelJob)', 'private class Handler')));

ok('主页列表 partial 集合补 partialForced',
  /partialNames\.addAll\(jobPartialFileNames\(\)\);\s*\n\s*synchronized \(partialForced\) \{ partialNames\.addAll\(partialForced\); \}/.test(ws));
ok('完成点仍为 lenUnknown→markPartial，否则 clearPartial',
  /if \(lenUnknown\) markPartial\(fname\); else clearPartial\(fname\);/.test(ws));

// ---- 4) manage.html partial 渲染与签名 ----
ok('manage.html 签名追加 partial 位', /sig\+=y\.name\+'#'\+y\.size\+'#'\+y\.date\+'#'\+\(y\.favorite\?1:0\)\+'#'\+\(y\.id!=null\?y\.id:'-'\)\+'#'\+\(y\.partial\?1:0\)\+'\|';/.test(mgr));
const acts = between(mgr, 'var acts=x.partial', 'h+=\'<article class="clip mgr-clip">\'');
ok('manage.html 按 x.partial 分支渲染操作区', acts.length > 100 && /x\.partial\s*\?/.test(acts));
const partialBranch = between(mgr, 'var acts=x.partial', ":('<a class=\"btn\" href=\"/play/'");
ok('partial 分支不输出电脑播放/电视播放/下载链接',
  partialBranch.length > 0
  && !/电脑播放/.test(partialBranch)
  && !/电视播放/.test(partialBranch)
  && !/\/api\/playontv/.test(partialBranch)
  && !/\/file\//.test(partialBranch)
  && !/href="\/play\//.test(partialBranch));
ok('partial 分支显示「完整性未验证，播放 / 下载已禁用」',
  /<span class="st">完整性未验证，播放 \/ 下载已禁用<\/span>/.test(partialBranch));
ok('partial 分支有 # 编号时给 ↻ 重试补全 链接（/api/download?id= + dlStart）',
  /x\.id!=null\?'<a class="btn" href="\/api\/download\?id='\+x\.id\+'" onclick="return dlStart\(this\)">↻ 重试补全<\/a>'/.test(partialBranch));
ok('partial 分支无 # 编号时提示去播放列表点 ↻ 重试补全',
  /<span class="st">请在播放列表点 ↻ 重试补全<\/span>/.test(partialBranch));
const fullCard = between(mgr, 'var acts=x.partial', "var me=document.getElementById('mgrList');");
ok('partial 分支之外仍保留收藏/删除按钮',
  /class="btn fav/.test(fullCard) && /class="btn del"/.test(fullCard) && /mgrFav\(this\)/.test(fullCard) && /mgrDel\(this\)/.test(fullCard));
ok('非 partial 分支仍输出电脑播放/电视播放/下载三个入口',
  /:\('<a class="btn" href="\/play\/'\+e\+'">▶ 电脑播放<\/a>'[\s\S]{0,260}电视播放[\s\S]{0,260}\/file\/'\+e\+'">⬇ 下载<\/a>'\)/.test(mgr));
ok('partial 卡片状态标明完整性未验证', /x\.partial\?'完整性未验证 · ':'已下载 · '/.test(mgr));
ok('manage.html 无 alert(', !/\balert\(/.test(mgr));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
