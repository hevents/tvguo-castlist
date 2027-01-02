/**
 * build 169 回归（v38 批次 D，131 §1.7 P2-03）：
 * 索引加载失败 vs 空片库 —— 阻止空导出并保留原件。
 *
 * 覆盖（源级断言；状态机行为由 tests/StoreIndexStateTest.java 实测）：
 *   1) Store：loadFailed / failKind / saveRejected 与 getter；load 失败标 too_large / corrupt；
 *      save 超限拒绝标 save_rejected 且 loadError 带原件路径；
 *   2) /api/list 增 storeState / storeFailKind（只增不改，旧字段保留）；
 *   3) /api/export：load 失败返回 409 JSON 错误（code=store_not_loaded），正常/readonly 仍导出；
 *   4) /api/exportraw：仅 !writable 开放，流式 64 KiB 输出原件，头部齐全且不写盘；
 *   5) 首页横幅按 load_failed / readonly 分支、路径经 esc()；导出 JSON 入口在 load_failed 禁用。
 *
 * 运行：node tests/P169IndexExportTest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
function rd(p) { return fs.readFileSync(path.join(root, p), 'utf8'); }
const ws = rd('apk_project/src/com/tvguo/castlist/WebServer.java');
const st = rd('apk_project/src/com/tvguo/castlist/Store.java');
const idxHtml = rd('apk_project/assets/ui/index.html');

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

// ---- 1) Store 两态 ----
ok('Store 新增 loadFailed / failKind / saveRejected 字段',
  /private volatile boolean loadFailed = false;/.test(st)
  && /private volatile String failKind = "";/.test(st)
  && /private volatile boolean saveRejected = false;/.test(st));
ok('Store 暴露 isLoadFailed / isSaveRejected / indexFilePath getter',
  /public boolean isLoadFailed\(\) \{ return loadFailed; \}/.test(st)
  && /public boolean isSaveRejected\(\) \{ return saveRejected; \}/.test(st)
  && /public File indexFilePath\(\) \{ return file; \}/.test(st));
const load = between(st, 'private synchronized void load() {', 'private boolean save() {');
ok('load 超限：loadFailed=true + failKind=too_large',
  /if \(file\.length\(\) > MAX_INDEX_BYTES\) \{[\s\S]{0,160}writable = false;[\s\S]{0,80}loadFailed = true;[\s\S]{0,80}failKind = "too_large";/.test(load));
ok('load 解析失败：loadFailed=true + failKind=corrupt',
  /writable = false;\s*\n\s*loadFailed = true;\s*\n\s*failKind = "corrupt";/.test(load));
const save = between(st, 'private boolean save() {', 'public synchronized boolean add(JSONObject info)');
ok('save 超限：writable=false + saveRejected=true + failKind=save_rejected',
  /writable = false;\s*\n\s*saveRejected = true;\s*\n\s*failKind = "save_rejected";/.test(save));
ok('save 超限 loadError 补原件路径',
  /loadError = "索引文件将超过 16MB 上限，已拒绝写盘并进入只读保护（原件保留："\s*\n\s*\+ file\.getAbsolutePath\(\) \+ "）";/.test(save));
ok('save 超限不置 loadFailed', !/loadFailed = true/.test(save));

// ---- 2) /api/list 状态字段 ----
ok('/api/list 保留旧字段 storeWritable/storeLoadedCount/storeError',
  /js\.put\("storeWritable", store\.isWritable\(\)\);/.test(ws)
  && /js\.put\("storeLoadedCount", store\.size\(\)\);/.test(ws)
  && /js\.put\("storeError", publicStoreError\(store\.getLoadError\(\)\)\);/.test(ws));
ok('/api/list 新增 storeState = load_failed | readonly | ok',
  /js\.put\("storeState", store\.isLoadFailed\(\) \? "load_failed"\s*\n\s*: \(!store\.isWritable\(\) \? "readonly" : "ok"\)\);/.test(ws));
ok('/api/list 新增 storeFailKind（save_rejected 优先）',
  /js\.put\("storeFailKind", store\.isSaveRejected\(\) \? "save_rejected" : store\.getFailKind\(\)\);/.test(ws));

// ---- 3) /api/export 防误备份 ----
const exp = between(ws, '} else if (path.equals("/api/export")) {', '} else if (path.equals("/api/exportraw")) {');
ok('/api/export load 失败时不再导出 []', /if \(store\.isLoadFailed\(\)\) \{/.test(exp)
  && !/sendJson\(store\.all\(\)\.toString\(\)\);\s*\n\s*\} else if \(path\.equals\("\/api\/exportraw"\)/.test(exp));
ok('/api/export 返回非 2xx JSON 错误体 code=store_not_loaded',
  /sendJsonStatus\(409, "Conflict",/.test(exp)
  && /\\"ok\\":false/.test(exp)
  && /\\"code\\":\\"store_not_loaded\\"/.test(exp)
  && /索引文件未能载入（超过 16MB 或损坏），/.test(exp)
  && /未导出任何记录；原文件保留且未被修改。请下载原文件备份后再处理。/.test(exp));
ok('/api/export 正常路径/readonly 仍导出 store.all()', /sendJson\(store\.all\(\)\.toString\(\)\);/.test(exp));
ok('sendJsonStatus 支持非 2xx 状态与 HEAD 只发头',
  /private void sendJsonStatus\(int code, String reason, String json\) throws IOException \{/.test(ws)
  && /if \(!headOnly\) os\.write\(data\);/.test(between(ws, 'private void sendJsonStatus(', 'private void serveExportRaw(')));
ok('/api/exportraw 路由已接线', /} else if \(path\.equals\("\/api\/exportraw"\)\) \{[\s\S]{0,160}serveExportRaw\(\);/.test(ws));

// ---- 4) /api/exportraw 流式原件 ----
const raw = between(ws, 'private void serveExportRaw() throws IOException {', 'private void drainRequest(InputStream in)');
ok('exportraw 仅 !writable 开放（正常可写返回 404）',
  /if \(store\.isWritable\(\)\) \{[\s\S]{0,200}404 Not Found/.test(raw));
ok('exportraw 路径固定取 Store.indexFilePath() 且文件不存在 404',
  /File f = store\.indexFilePath\(\);/.test(raw) && /!f\.isFile\(\)/.test(raw) && /404 Not Found/.test(raw));
ok('exportraw 头部：octet-stream / attachment cast_playlist.json / Content-Length / no-store / nosniff',
  /Content-Type: application\/octet-stream/.test(raw)
  && /Content-Disposition: attachment; filename=\\"cast_playlist\.json\\"/.test(raw)
  && /Content-Length: "\)\.append\(len\)/.test(raw)
  && /Cache-Control: no-store/.test(raw)
  && /X-Content-Type-Options: nosniff/.test(raw));
ok('exportraw 64 KiB 流式且只读原文（不改 mtime/不截断）',
  /byte\[\] buf = new byte\[65536\];/.test(raw)
  && /new FileInputStream\(f\)/.test(raw)
  && !/FileOutputStream|delete\(\)|setLastModified|\.length\(\)\s*;[\s\S]{0,40}write/.test(raw));
ok('exportraw 支持 HEAD 只发头', /if \(headOnly\) \{ os\.flush\(\); return; \}/.test(raw));

// ---- 5) 首页横幅与导出入口 ----
const listHtml = between(ws, 'private String listHtml() {', 'private String downloadProgressHtml(');
ok('listHtml 路径经 esc() 后再进 HTML', /String idxPath = esc\(store\.indexFilePath\(\) == null \? "" : store\.indexFilePath\(\)\.getAbsolutePath\(\)\);/.test(listHtml));
ok('横幅先判 load_failed 分支',
  /if \(store\.isLoadFailed\(\)\) \{[\s\S]{0,600}未能载入[\s\S]{0,200}不是空片库[\s\S]{0,200}原件已保留未覆盖[\s\S]{0,200}\+ idxPath/.test(listHtml));
ok('load_failed 横幅提供 /api/exportraw 原索引下载按钮',
  /未能载入[\s\S]{0,800}href=\\"\/api\/exportraw\\">⬇ 下载原索引文件/.test(listHtml));
ok('readonly 横幅文案（16MB 上限/只读保护/本次修改未写入/已载入 N 条）且可下载原件',
  /else if \(!store\.isWritable\(\)\) \{[\s\S]{0,600}16MB 上限（或只读保护），本次修改未写入[\s\S]{0,200}已载入 " \+ store\.size\(\) \+ " 条[\s\S]{0,400}href=\\"\/api\/exportraw\\"/.test(listHtml));
ok('正常空库无横幅（roBanner 初始为空且仅两分支赋值）',
  /String roBanner = "";/.test(listHtml)
  && (listHtml.match(/roBanner = "<div/g) || []).length === 2);
ok('横幅占位仍在 index.html #dyn 之外', /\{\{RO_BANNER\}\}[\s\S]{0,80}<div id="dyn">/.test(idxHtml));

const listBody = between(ws, 'private String buildListBodyHtml() {', 'private String webdavPageHtml()');
ok('load_failed 时导出 JSON 入口替换为禁用提示（不再输出 /api/export 链接）',
  /store\.isLoadFailed\(\)\s*\n\s*\? "<span class=\\"btn\\" style=\\"opacity:\.5;cursor:not-allowed\\"[^>]*>⬇ 导出 JSON（不可用）<\/span>"\s*\n\s*: "<a class=\\"btn\\" href=\\"\/api\/export\\" title=\\"导出全部投屏记录为 JSON 原始数据\\">⬇ 导出 JSON<\/a>"/.test(listBody));
ok('正常/readonly 仍保留 /api/export 导出按钮', /href=\\"\/api\/export\\" title=\\"导出全部投屏记录为 JSON 原始数据\\">⬇ 导出 JSON/.test(listBody));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
