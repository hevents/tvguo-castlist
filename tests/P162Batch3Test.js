/**
 * build 162 回归（v37 批次 B，123 计划批次 B）：
 *   P1-05 记录批删签名 v2：绑「所选集合 id+uuid」+「实际可删集合」（缩小可跳过，变大/换身份 → 409）
 *   P2-13 级联收集排除 lan_only；删局域网记录只删记录、绝不碰同名文件
 *   P2-02 allocFileName 首次分配也查磁盘同名文件（无索引孤儿不再被覆盖）
 *   P2-03 Store.save() 与 load() 同口径 16MB 上限（超限拒绝写盘并只读保护；load 失败摘要带原件路径）
 *   P2-11 /api/delete?name= 删成品后同步清理非在途 jobs；列表「已保存」必须同时有文件
 *
 * 运行：node tests/P162Batch3Test.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const ws = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/WebServer.java'), 'utf8');
const st = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/Store.java'), 'utf8');
const idx = fs.readFileSync(path.join(root, 'apk_project/assets/ui/index.html'), 'utf8');
const mob = fs.readFileSync(path.join(root, 'mobile_apk_project/src/com/tvguo/castlist/mobile/MainActivity.java'), 'utf8');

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

ok('BUILD_NO = 164', /private static final String BUILD_NO = "164";/.test(ws));

// ---- P1-05：批删签名 v2 ----
const rb = between(ws, 'path.equals("/api/recordbatchpreview")', 'path.equals("/api/deletebatch")');
ok('P1-05: 新签名 recordBatchSig(found, del)（v2:foundHash:delIds，绑 uuid）',
  /private String recordBatchSig\(List<String> found, List<String> del\) \{/.test(ws)
  && /r\.optString\("uuid", ""\)/.test(ws)
  && /"v2:" \+ sha16\(fh\.toString\(\)\) \+ ":" \+ dh\.toString\(\);/.test(ws));
ok('P1-05: sha16 摘要工具存在（SHA-256 前 16 hex，定长）',
  /private static String sha16\(String s\) \{/.test(ws)
  && /MessageDigest\.getInstance\("SHA-256"\)/.test(ws));
ok('P1-05: 预览/提交都改用 recordBatchSig，且不再 cascadeSig(found)',
  /String sig = recordBatchSig\(found, del\);/.test(rb) && !/cascadeSig\(found\)/.test(rb));
ok('P1-05: 提交校验用 checkRecordBatchSig（非字符串直等）',
  /if \(expectSig\.isEmpty\(\) \|\| checkRecordBatchSig\(expectSig, sig\) != 0\) \{/.test(rb));
ok('P1-05: 校验规则 = 身份一致 + 当前可删 ⊆ 预览可删（缩小跳过，变大/换成员 409）',
  /private static int checkRecordBatchSig\(String expectSig, String curSig\) \{/.test(ws)
  && /if \(!curSig\.startsWith\(prefix\)\) return 1; \/\/ 所选集合身份已变/.test(ws)
  && /if \(!x\.isEmpty\(\) && !pDel\.contains\(x\)\) return 1; \/\/ 可删集合变大 \/ 换成员 → 拒绝/.test(ws));
ok('P1-05: 非 v2 旧格式签名一律 409（同版本预览必为新格式；客户端只原样回传不透明 sig）',
  /if \(expectSig == null \|\| curSig == null \|\| !expectSig\.startsWith\("v2:"\) \|\| !curSig\.startsWith\("v2:"\)\) return 1;/.test(ws));
ok('P1-05: 客户端零改动（index.html / 手机端仍原样回传 p.sig）',
  /recordbatch\?'\+q\+'&sig='\+encodeURIComponent\(p\.sig\|\|''\)/.test(idx)
  && /\/api\/recordbatch\?ids=" \+ ids/.test(mob));

// ---- P2-13：lan_only 不级联 ----
const collect = between(ws, 'private List<String> collectCascadeIds(String fn, JSONArray titlesOut) {', 'private static String cascadeSig(');
ok('P2-13: collectCascadeIds 跳过 lan_only 记录',
  /if \(r\.optBoolean\("lan_only", false\)\) continue;/.test(collect));
const delPreview = between(ws, 'path.equals("/api/deletepreview")', 'path.equals("/api/deletefull")');
ok('P2-13: deletepreview id 分支 lan_only → 只删它自己、fileExists 强制 false',
  /if \(rec\.optBoolean\("lan_only", false\)\) \{[\s\S]{0,500}lanOnlyTarget = true;[\s\S]{0,300}ids\.add\(id\);/.test(delPreview)
  && /lanOnlyTarget \? false : pf\.exists\(\)/.test(delPreview));
const delFull = between(ws, 'path.equals("/api/deletefull")', 'path.equals("/api/setresume")');
ok('P2-13: deletefull id 分支 lan_only → ids=[id]，performCascadeDelete(..., lanOnlyRec)',
  /boolean lanOnlyRec = rec\.optBoolean\("lan_only", false\);/ .test(delFull)
  && /sendJson\(performCascadeDelete\(ids, fn, cascadeTitles, lanOnlyRec\)\.toString\(\)\);/.test(delFull));
const pcd = between(ws, 'private JSONObject performCascadeDelete(List<String> ids, String fn, JSONArray titles, boolean skipFile) {', 'private JSONObject performBatchCascadeDelete');
ok('P2-13: performCascadeDelete skipFile=true 时文件/残片/标记一概不碰',
  /if \(skipFile\) \{[\s\S]{0,200}fileDeleted = true;[\s\S]{0,120}\} else \{[\s\S]{0,300}cleanupPartFiles\(fn\);/.test(pcd));
ok('P2-13: 旧 3 参重载保留并委托（既有调用不破坏）',
  /private JSONObject performCascadeDelete\(List<String> ids, String fn, JSONArray titles\) \{\s*\n\s*return performCascadeDelete\(ids, fn, titles, false\);/.test(ws));

// ---- P2-02：allocFileName 查磁盘 ----
const alloc = between(ws, 'private String allocFileName(final String id, final JSONObject rec) throws IOException {', 'private void recoverOldFiles()');
ok('P2-02: 首次分配同时查索引占用与磁盘存在',
  /if \(!taken\.contains\(base\) && !new File\(dlDir, base\)\.exists\(\)\) \{/.test(alloc));
ok('P2-02: 已有 file 字段的记录仍沿用原名；冲突序号查「占用 ∪ 磁盘」不变',
  /if \(cur != null && !cur\.isEmpty\(\)\) return new File\(cur\)\.getName\(\);/.test(alloc)
  && /while \(taken\.contains\(cand\) \|\| new File\(dlDir, cand\)\.exists\(\)\) \{/.test(alloc));

// ---- P2-03：Store 16MB 口径统一 ----
ok('P2-03: MAX_INDEX_BYTES 常量（16MB）load/save 共用',
  /private static final long MAX_INDEX_BYTES = 16L \* 1024 \* 1024;/.test(st)
  && /if \(file\.length\(\) > MAX_INDEX_BYTES\) \{/.test(st));
const save = between(st, 'private boolean save() {', 'public synchronized boolean add(JSONObject info)');
ok('P2-03: save() 超限拒绝写盘 + 只读保护（不覆盖原件）',
  /if \(data\.length > MAX_INDEX_BYTES\) \{[\s\S]{0,260}writable = false;[\s\S]{0,200}loadError = "索引文件将超过 16MB 上限/.test(save)
  && /Store save refused: serialized /.test(save));
ok('P2-03: load 失败摘要带原件保留路径',
  /原件保留：" \+ file\.getAbsolutePath\(\)/.test(st)
  && /原件保留：" \+ file\.getAbsolutePath\(\)/.test(between(st, 'private synchronized void load() {', 'private boolean save()')));

// ---- P2-11：/api/delete 收尾 jobs + 列表已保存须有文件 ----
const apiDel = between(ws, 'else if (path.equals("/api/delete")) {', 'path.equals("/api/deletepreview")');
ok('P2-11: /api/delete 删成品后清掉指向该文件的非在途 job（在途任务不动）',
  /if \(jb != null && !"downloading"\.equals\(jobStatus\(jb\)\)\) \{[\s\S]{0,120}jobs\.remove\(rid\)/.test(apiDel)
  && /clearedJobs/.test(apiDel));
const listBody = between(ws, 'private String buildListBodyHtml()', 'private static String publicStoreError');
ok('P2-11: 列表「已保存」分支必须 hasFile（done 但文件不在 → 落入未下载可重下）',
  /\} else if \(hasFile\) \{/.test(listBody) && !/"done"\.equals\(st\) \|\| hasFile/.test(listBody));
ok('P2-11: 已保存分支文件名/大小改取磁盘扫描值（savedName / savedLen）',
  /\} else if \(hasFile\) \{[\s\S]{0,600}String fn = savedName;/.test(listBody)
  && /\} else if \(hasFile\) \{[\s\S]{0,600}long size = savedLen;/.test(listBody));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
