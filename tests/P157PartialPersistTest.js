/**
 * build 157 回归（v37 评审 P1-07）：完整性未验证状态落盘 —— <file>.partial 旁路标记。
 *
 * 覆盖（源码级断言，配套 tests/PartialMarkTest.java 的命名规则单测）：
 *   1) 标记对列表 / WebDAV / 统计不可见（isTransientFile 命中），且不被空间清理与 24h 残片回收误删；
 *   2) 只有「partial 完成」写标记、「done」清标记；失败 / 取消分支不碰标记（不能自动升级为完整）；
 *   3) 成品被删除（级联单删 / 批量 / 空间清理 / 旧接口 / 孤儿回收）时标记跟着删；
 *   4) 管理页、/file/、/play/、/api/playontv、开机重播统一按「磁盘标记 ∪ 内存 job」拦截；
 *   5) 手机端走 /api/files 的 partial 字段（与本项同一集合），无需改手机端；
 *   6) BUILD_NO = 157。
 *
 * 运行：node tests/P157PartialPersistTest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const read = function (p) { return fs.readFileSync(path.join(root, p), 'utf8'); };
const ws = read('apk_project/src/com/tvguo/castlist/WebServer.java');
const pm = read('apk_project/src/com/tvguo/castlist/PartialMark.java');

let pass = 0, fail = 0;
function ok(n, c, d) {
  if (c) { pass++; console.log('PASS ' + n + (d ? ' (' + d + ')' : '')); }
  else { fail++; console.log('FAIL ' + n + ' ' + (d || '')); }
}
/** 取出从 marker 起、到下一个 "\n    }" 之前的函数体（粗略，足够做「某调用是否在函数内」断言） */
function fnBody(marker, span) {
  const i = ws.indexOf(marker);
  if (i < 0) return '';
  return ws.slice(i, i + (span || 2500));
}

ok('BUILD_NO 数字型且 >= 157', (function(){ var m = /private static final String BUILD_NO = "(\d+)";/.exec(ws); return m && parseInt(m[1], 10) >= 157; })());

// ---- 1) 命名规则类存在且被使用 ----
ok('PartialMark 类存在（SUFFIX=.partial）', /public static final String SUFFIX = "\.partial"/.test(pm));
ok('WebServer 使用 PartialMark.isMarker / markerName', /PartialMark\.isMarker\(/.test(ws) && /PartialMark\.markerName\(/.test(ws));

// ---- 2) 不可见 + 不被误清 ----
const transient = fnBody('private static boolean isTransientFile(String name)', 600);
ok('isTransientFile 命中标记（列表/WebDAV/统计/file 都不显示它）', /if \(PartialMark\.isMarker\(name\)\) return true;/.test(transient));
// build 159（F-2）ensureSpace 函数体加长（含取消复核），窗口 6000 → 10000
const esc = fnBody('private synchronized boolean ensureSpace(long required, File exclude, long reserveOverride, JSONObject cancelJob)', 10000);
ok('ensureSpace 跳过标记文件（不当作 stale .part 回收）', /if \(PartialMark\.isMarker\(f\.getName\(\)\)\) continue;/.test(esc));
const csp = fnBody('private void cleanupStaleParts()', 1600);
ok('cleanupStaleParts 跳过标记（24h 残片回收不能删除标记）', /if \(PartialMark\.isMarker\(n\)\) continue;/.test(csp));

// ---- 3) 写/清时机 ----
ok('progressive 完成点：lenUnknown→markPartial，否则 clearPartial（同一句互斥）',
  /if \(lenUnknown\) markPartial\(fname\); else clearPartial\(fname\);/.test(ws));
const hls = fnBody('long size = downloadHls(url, out, id, j, hlsDur);', 6000);
ok('HLS 完成点清标记（重下成功后不再拦截）', /clearPartial\(fname\);/.test(hls));
const catchBlk = fnBody('} catch (final Exception e) {', 1400);
ok('下载失败/取消分支不调用 clearPartial', catchBlk.length > 0 && !/clearPartial\(/.test(catchBlk));
const errBranch = fnBody('err.put("status", "error");', 400);
ok('error 分支不调用 clearPartial', errBranch.length > 0 && !/clearPartial\(/.test(errBranch));

// ---- 4) 删除成品时标记跟着删 ----
const cascade = fnBody('private JSONObject performCascadeDelete(List<String> ids, String fn, JSONArray titles)', 1500);
ok('performCascadeDelete 清标记', /clearPartial\(fn\);/.test(cascade));
const batchDel = fnBody('private JSONObject performBatchCascadeDelete(List<String> names, List<String> ids)', 1600);
ok('performBatchCascadeDelete 清标记', /clearPartial\(fn\);/.test(batchDel));
const delOne = fnBody('boolean ok = f.exists() && f.isFile() && f.delete();', 300);
ok('/api/delete 删文件后清标记', /if \(ok\) clearPartial\(fn\);/.test(delOne));
const delBatch = fnBody('boolean del = f.exists() && f.isFile() && f.delete();', 300);
ok('/api/deletebatch 删文件后清标记', /if \(del\) clearPartial\(n\);/.test(delBatch));
ok('ensureSpace 删文件后清标记', /clearPartial\(f\.getName\(\)\);/.test(esc));
const orphan = fnBody('private boolean discardIfOrphaned(String id, JSONObject job, File finalOut)', 900);
ok('discardIfOrphaned 清标记', /clearPartial\(finalOut\.getName\(\)\);/.test(orphan));
ok('启动回收孤儿标记 cleanupOrphanPartialMarkers 已接线',
  /cleanupOrphanPartialMarkers\(\);/.test(ws) && /private void cleanupOrphanPartialMarkers\(\)/.test(ws));

// ---- 5) 统一拦截：管理页 / /file/ / /play/ / playontv / 重播 ----
const listBody = fnBody('private String buildListBodyHtml()', 6000);
ok('管理页 partial 集合 = scan.partialMarkers ∪ jobPartialFileNames()',
  /Set<String> partialNames = new HashSet<String>\(scan\.partialMarkers\);/.test(listBody));
ok('管理页分支按「job=partial 或 磁盘标记命中」进入 partial 状态',
  /"partial"\.equals\(st\) \|\| \(hasFile && partialNames\.contains\(savedName\)\)/.test(listBody));
ok('管理页 partial 分支不再给播放/下载按钮，只留重试补全',
  !/电脑播放/.test(listBody.slice(listBody.indexOf('"partial".equals(st) || (hasFile'), listBody.indexOf('} else if ("done".equals(st) || hasFile)')))
  && /重试补全/.test(listBody));
ok('partialFileNames() 合并磁盘标记', /if \(!PartialMark\.isMarker\(n\)\) continue;/.test(fnBody('private Set<String> partialFileNames()', 900)));
ok('scanDlDir 采集 partialMarkers', /s\.partialMarkers\.add\(PartialMark\.fileNameOf\(n\)\);/.test(ws));
const serveFile = fnBody('private void serveFile(String name, String query)', 2000);
ok('serveFile 对 partial 回 409（/file/ 与 WebDAV /dav/ 同口径）', /if \(isPartialNow\(f\.getName\(\)\)\) \{/.test(serveFile) && /409 Conflict/.test(serveFile));
const playPage = fnBody('private void servePlayPage(String name)', 900);
ok('servePlayPage 拦截 partial', /if \(isPartialNow\(new File\(name\)\.getName\(\)\)\) \{/.test(playPage));
const playTv = fnBody('public String playOnTv(String name)', 900);
ok('playOnTv 拦截 partial', /if \(isPartialNow\(f\.getName\(\)\)\) return/.test(playTv));
const resume = fnBody('public String resumeLastPlayed()', 1600);
ok('resumeLastPlayed 跳过 partial（继续找更早的完整文件）', /if \(isPartialNow\(fn\)\) \{/.test(resume) && /continue;/.test(resume));

// ---- 6) 手机端同一字段，无改动 ----
const mob = read('mobile_apk_project/src/com/tvguo/castlist/mobile/MainActivity.java');
ok('手机端仍按 /api/files partial 字段拦截（同一集合，无需改手机）', /optBoolean\("partial", false\)/.test(mob));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
