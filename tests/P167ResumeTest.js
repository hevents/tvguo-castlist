/**
 * build 167 回归（v38 批次 B / P1-01 + P1-02）：下载完整性。
 *   P1-01：断点续传必须有可信实体依据（强 ETag 或 LM+已知总长）；
 *          无 .rmeta / 不可信 / 只 len → 丢弃整份重下；206 必须回显同一校验器；
 *          已下满捷径需可信依据 + 回显一致 + 数字总长；.rmeta 写 k；弱 ETag 不可用。
 *   P1-02：206 不写 getLen；Content-Range 总长 `*` → crTotalUnknown，保持 partial；
 *          至多一次确认探测（Range: bytes=0-0 / HEAD）；数字总长仍按 crTotal 补齐（V06）。
 * 配套 JVM：EntityTrustTest / ResumePolicyTest / ContentRangePolicyTest。
 *
 * 运行：node tests/P167ResumeTest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const ws = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/WebServer.java'), 'utf8');
const rm = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/ResumeMeta.java'), 'utf8');
const et = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/EntityTrust.java'), 'utf8');
const rp = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/ResumePolicy.java'), 'utf8');
const cr = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/ContentRangePolicy.java'), 'utf8');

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

const prog = between(ws, 'private long downloadProgressive(String url, File out, JSONObject job) throws IOException {', 'private long probeContentLength(');
const doHttp = between(ws, 'private long doHttpDownload(String url, File out, long exist, JSONObject j) throws IOException {', 'private long downloadHls(');
const head = between(ws, 'private long probeContentLength(String url, JSONObject job) {', 'private long probeTotalConfirm(String url, JSONObject job) {');
const probe = between(ws, 'private long probeTotalConfirm(String url, JSONObject job) {', 'private long doHttpDownload(');
const wrm = between(ws, 'private void writeResumeMeta(File partial, JSONObject j) {', 'private void clearRmetaOf(File base) {');
const vep = between(ws, 'private boolean verifyEntityPrefix(String url, File out, long remoteLen, JSONObject job) {', 'private boolean isPartialNow(String fname) {');

ok('BUILD_NO = 167', /private static final String BUILD_NO = "170";/.test(ws));

// ---- P1-01：纯类与 .rmeta 格式 ----
ok('EntityTrust 纯类存在（强/弱 ETag、Last-Modified、usable/pick/responseMatches）',
  /class EntityTrust/.test(et) && /isStrongEtag\(/.test(et) && /isWeakEtag\(/.test(et)
  && /isLastModified\(/.test(et) && /boolean usable\(/.test(et) && /String\[\] pick\(/.test(et)
  && /boolean responseMatches\(/.test(et));
ok('ResumePolicy 纯类存在（entryUsable / shortcutAllowed / accept206）',
  /class ResumePolicy/.test(rp) && /entryUsable\(/.test(rp) && /shortcutAllowed\(/.test(rp) && /accept206\(/.test(rp));
ok('ContentRangePolicy 纯类存在（totalUnknown / shouldWriteGetLen / canClearLenUnknownByGetLen / fillByCrTotal）',
  /class ContentRangePolicy/.test(cr) && /totalUnknown\(/.test(cr) && /shouldWriteGetLen\(/.test(cr)
  && /canClearLenUnknownByGetLen\(/.test(cr) && /fillByCrTotal\(/.test(cr));
ok('ResumeMeta 写 k 字段（四参 write，三参旧签名保留并推断 k）',
  /static void write\(File base, String validator, long len\) \{\s*\n\s*write\(base, validator, len, EntityTrust\.classify\(validator\)\);/.test(rm)
  && /static void write\(File base, String validator, long len, String kind\)/.test(rm)
  && /o\.put\("k", k\);/.test(rm));
ok('ResumeMeta 读旧文件缺 k 按值推断（向后兼容）',
  /if \(!o\.has\("k"\)\) o\.put\("k", EntityTrust\.classify\(o\.optString\("v", ""\)\)\);/.test(rm));
ok('ResumeMeta 写入的 k 一律按值分类（弱 ETag / 未知串 → ""）',
  /String k = EntityTrust\.classify\(v\);/.test(rm));
ok('writeResumeMeta 传 validatorKind 并走四参 write',
  /String k = \(j != null\) \? j\.optString\("validatorKind", ""\) : "";/.test(wrm)
  && /ResumeMeta\.write\(partial, v, len, k\);/.test(wrm));
ok('writeResumeMeta：crTotalUnknown（总长 *）一律写 len=0；len 只取 crTotal/getLen/metaLen',
  /!j\.optBoolean\("crTotalUnknown", false\)/.test(wrm)
  && /len = cr > 0 \? cr : \(gl > 0 \? gl : \(ml > 0 \? ml : 0\)\);/.test(wrm)
  && !/optLong\("total"/.test(wrm));

// ---- P1-01：入口准入（删除盲续传） ----
ok('入口仅按 ResumePolicy.entryUsable 接纳断点（rm 存在 + 可信 v + 长度一致）',
  /ResumePolicy\.entryUsable\(rm != null, mV, mK, mLen, remoteLen\)/.test(prog));
ok('无 .rmeta / 不可信校验器 / 弱 ETag / 只有 len → 丢弃残片与 meta 整份重下',
  /resume evidence missing\/untrusted — discard partial and redownload whole/.test(prog)
  && /if \(!usable\) \{[\s\S]{0,400}out\.delete\(\)[\s\S]{0,200}clearRmetaOf\(out\);[\s\S]{0,100}exist = 0;/.test(prog));
ok('盲续传分支已删除（不再有「维持旧盲续传」/ freshV）',
  !/维持旧「盲续传」/.test(prog) && !/盲续传行为/.test(prog) && !/freshV/.test(prog));
ok('绑定旧断点实体写 validator + validatorKind（If-Range 只用可信校验器）',
  /jobPut\(job, "validator", mV\);/.test(prog)
  && /jobPut\(job, "validatorKind", ResumePolicy\.boundKind\(true, mV, mK\)\);/.test(prog)
  && /jobPut\(job, "metaLen", metaLen\)/.test(prog));
ok('长度变化仍丢弃（entity length changed）', /entity length changed \(/.test(prog));
ok('入口 metaLen 同步进 job（供 206 强校验与 .rmeta 刷新）', /jobPut\(job, "metaLen", 0\);/.test(prog) && /jobPut\(job, "metaLen", metaLen\);/.test(prog));
ok('旧三参 ResumeMeta.write 仍保留（旧测试/兼容）', /static void write\(File base, String validator, long len\)/.test(rm));

// ---- P1-01：已下满捷径收紧 ----
ok('verifyEntityPrefix 先要求可信依据（无可信校验器直接 false）',
  vep.indexOf('EntityTrust.kindOf(v, vk).isEmpty()') > 0
  && vep.indexOf('EntityTrust.kindOf(v, vk).isEmpty()') < vep.indexOf('openConnection()'));
ok('verifyEntityPrefix 206 必须回显一致校验器（EntityTrust.responseMatches）',
  /if \(!EntityTrust\.responseMatches\(v, vk,\s*\n\s*c\.getHeaderField\("ETag"\), c\.getHeaderField\("Last-Modified"\)\)\) \{/.test(vep));
ok('verifyEntityPrefix 必须有 Content-Range 且数字总长 == remoteLen（* 不通过）',
  /if \(crParts == null\) \{[\s\S]{0,160}return false;/.test(vep)
  && /if \(crParts\[2\] <= 0 \|\| crParts\[2\] != remoteLen\) \{/.test(vep));
ok('verifyEntityPrefix 前缀逐字节比对保留为附加检查，最终走 ResumePolicy.shortcutAllowed',
  /remote\[i\] != local\[i\]/.test(vep)
  && /return ResumePolicy\.shortcutAllowed\(true, true, true, crParts\[0\], crParts\[2\], true, remoteLen\);/.test(vep));
ok('已下满捷径失败 → 删成品断点清 meta 后整份重下', /entity mismatch on already-complete path[\s\S]{0,400}clearRmetaOf\(out\);[\s\S]{0,200}exist = 0;/.test(prog));

// ---- P1-01：206 强校验 ----
ok('If-Range 仅在存在可信校验器时发送', /boolean savedTrusted = !EntityTrust\.kindOf\(savedValidator, savedKind\)\.isEmpty\(\);/.test(doHttp)
  && /if \(exist > 0 && savedTrusted\) \{\s*\n\s*conn\.setRequestProperty\("If-Range", savedValidator\);/.test(doHttp));
ok('206 带 If-Range 时必须回显校验器且与 .rmeta 总长一致（ResumePolicy.accept206）',
  /boolean echoOk = EntityTrust\.responseMatches\(savedValidator, savedKind, rEtag, rLm\);/.test(doHttp)
  && /if \(!ResumePolicy\.accept206\(true, echoOk, crTotal, metaNow\)\) \{/.test(doHttp));
ok('206 强校验失败 → 删残片清 meta、重置 job 校验器后从 0 整份重下（不拼接）',
  /206 validator\/total mismatch[\s\S]{0,900}clearRmetaOf\(out\);[\s\S]{0,400}jobPut\(j, "validator", ""\);[\s\S]{0,500}return doHttpDownload\(url, out, 0, j\);/.test(doHttp));
ok('206 无历史依据时仅采纳可信强 ETag/LM（EntityTrust.pick，弱 ETag 忽略）',
  /本次 206 带可信强 ETag\/LM 而此前无依据 → 采纳/.test(doHttp)
  && /String\[\] pk = EntityTrust\.pick\(conn\.getHeaderField\("ETag"\), conn\.getHeaderField\("Last-Modified"\)\);/.test(doHttp)
  && /jobPut\(j, "validatorKind", pk\[1\]\);/.test(doHttp));
ok('非 206（200 全量/restart）按响应头重新绑定实体并清旧 metaLen/crTotal',
  /if \(!sawRange206 && j != null\) \{[\s\S]{0,900}jobPut\(j, "metaLen", 0\);/.test(doHttp));
ok('响应解析后、读体前即写目标临时文件 .rmeta（writeResumeMeta(target, j)）',
  doHttp.indexOf('writeResumeMeta(target, j);') > doHttp.indexOf('File target = restart ?'),
  'idx=' + doHttp.indexOf('writeResumeMeta(target, j);'));
ok('restart 发布后刷新旁路 meta（新实体标识）',
  /restart download published: [\s\S]{0,300}writeResumeMeta\(out, j\);/.test(doHttp));

// ---- P1-02：206 不写 getLen / crTotalUnknown / 确认探测 / V06 补齐 ----
ok('实收删除：不再有 jobPut(j,"getLen", base+need) 的无条件写法', !/jobPut\(j, "getLen", base \+ need\)/.test(ws));
ok('getLen 仅 200 全量且 Content-Length 存在时写（ContentRangePolicy.shouldWriteGetLen）',
  /if \(ContentRangePolicy\.shouldWriteGetLen\(sawRange206, 0, need\)\) jobPut\(j, "getLen", need\);/.test(doHttp)
  && /else jobPut\(j, "getLen", -1\);/.test(doHttp));
ok('206 分支用 ContentRangePolicy.totalUnknown 标 crTotalUnknown 并写 crTotal=-1',
  /boolean crUnk = ContentRangePolicy\.totalUnknown\(true, crTotal\);/.test(doHttp)
  && /jobPut\(j, "crTotal", -1\);\s*\n\s*jobPut\(j, "crTotalUnknown", true\);/.test(doHttp));
ok('206 总长未知时进度分母不拿区间长度冒充（ContentRangePolicy.progressDenominator）',
  /long remote = ContentRangePolicy\.progressDenominator\(sawRange206, crTotal, need, base,/.test(doHttp)
  && !/\(crTotal > 0\) \? crTotal : \(need > 0\) \? \(base \+ need\)/.test(doHttp));
ok('未知长度分支：crTotalUnknown 时绝不清 lenUnknown（canClearLenUnknownByGetLen）',
  /ContentRangePolicy\.canClearLenUnknownByGetLen\(crTotalUnknown, false, getLen, total, crTotal\)/.test(prog));
ok('crTotalUnknown → 至多一次确认探测（crProbeDone 门控 + probeTotalConfirm）',
  /if \(job != null && !job\.optBoolean\("crProbeDone", false\)\) \{\s*\n\s*jobPut\(job, "crProbeDone", true\);\s*\n\s*probed = probeTotalConfirm\(url, job\);/.test(prog));
ok('探测仍失败 → 保持 lenUnknown 直接 return total（partial，不进补齐循环）',
  /Content-Range total unknown \(\*\), keep partial: [\s\S]{0,200}jobPut\(job, "lenUnknown", true\);\s*\n\s*return total;/.test(prog));
ok('探测得到数字总长 → 清 crTotalUnknown 并走 ContentRangePolicy.fillByCrTotal 补齐循环（V06）',
  /crTotal = probed;\s*\n\s*crTotalUnknown = false;/.test(prog)
  && /else if \(ContentRangePolicy\.fillByCrTotal\(crTotalUnknown, crTotal\)\) \{/.test(prog));
ok('probeTotalConfirm 用 Range: bytes=0-0 + parseContentRange，失败回退 probeContentLength',
  /c\.setRequestProperty\("Range", "bytes=0-0"\);/.test(probe)
  && /long\[\] parts = parseContentRange\(c\.getHeaderField\("Content-Range"\)\);/.test(probe)
  && /return probeContentLength\(url, job\);/.test(probe));
ok('probeContentLength 只采纳可信校验器（EntityTrust.pick + validatorKind）',
  /String\[\] pk = EntityTrust\.pick\(c\.getHeaderField\("ETag"\), c\.getHeaderField\("Last-Modified"\)\);/.test(head)
  && /jobPut\(job, "validatorKind", pk\[1\]\);/.test(head));
ok('R04 同任务无校验器仍逐轮补齐：数字总长循环 + doHttpDownload(url,out,total,job) 保留',
  /while \(total < remoteLen\) \{/.test(prog) && /total = doHttpDownload\(url, out, total, job\);/.test(prog)
  && /if \(!ResumePolicy\.accept206|ResumePolicy\.accept206\(true, echoOk, crTotal, metaNow\)/.test(doHttp));
ok('416 未知长度重试与实体更换分支保留（metaLen 同步清零）',
  /416 with unknown length, retry whole file[\s\S]{0,600}metaLen = 0;/.test(prog));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
