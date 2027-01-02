/**
 * build 161 回归（v37 批次 A 热修，123 计划批次 A / 122 核查 F-5 / F-6 / F-7）：
 *   F-5  直连 media playlist 被 30x 跳转后，分片基址用最终响应地址（mediaUrl = baseUrl）
 *   F-6① verifyEntityPrefix 样本 16B → 64KB；只接受 206（200 整包不通过）；起始偏移须为 0
 *   F-6② 断点 .rmeta 记录的 len 与 206 Content-Range 总长交叉核对（不符 → 残片作废整份重下）
 *   F-6③ cleanupPartFiles 删残片时成对清 .rmeta + 回收孤儿 .rmeta
 *   F-7  P159Batch1Test 兼容发布仓干净目录（README 路径回退）
 *
 * 运行：node tests/P161Batch1Test.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const ws = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/WebServer.java'), 'utf8');
const rm = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/ResumeMeta.java'), 'utf8');
const p159 = fs.readFileSync(path.join(root, 'tests/P159Batch1Test.js'), 'utf8');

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

ok('BUILD_NO = 165', /private static final String BUILD_NO = "170";/.test(ws));

const hls = between(ws, 'private long downloadHls(', 'private String[] httpGetText(');
const prog = between(ws, 'private long downloadProgressive(String url, File out, JSONObject job) throws IOException {', 'private long probeContentLength(');
const cpf = between(ws, 'private void cleanupPartFiles(String fname)', 'private static boolean isTransientFile(');

// ---- F-5：直连 media playlist 跳转分支 ----
ok('F-5: 直连 media playlist 分支默认基址改为 baseUrl（最终响应地址）',
  /String mediaUrl = baseUrl;/.test(hls) && !/String mediaUrl = masterUrl;/.test(hls));
ok('F-5: 主清单/变体/分片解析链保持（baseUrl → vg[1] → resolveUrl(mediaUrl, s)）',
  /String baseUrl = got\[1\];/.test(hls)
  && /mediaUrl = vg\[1\];/.test(hls)
  && /segs\.add\(resolveUrl\(mediaUrl, s\)\);/.test(hls));

// ---- F-6①：verifyEntityPrefix 强化 ----
ok('F-6①: 样本 64KB（SAMPLE = 64 * 1024），Range 按 SAMPLE 计算',
  /final int SAMPLE = 64 \* 1024;/.test(ws)
  && /c\.setRequestProperty\("Range", "bytes=0-" \+ \(SAMPLE - 1\)\);/.test(ws));
ok('F-6①: 非 206（200 整包 / 忽略 Range / If-Range 回整包）不通过',
  /if \(code != 206\) \{[\s\S]{0,200}return false;/.test(ws));
ok('F-6①: 206 须校验 Content-Range 起点 = 0 与数字总长 = remoteLen（build 167：`*` 总长也拒）',
  /if \(crParts\[0\] != 0\) \{[\s\S]{0,160}return false;/.test(ws)
  && /if \(crParts\[2\] <= 0 \|\| crParts\[2\] != remoteLen\) \{/.test(ws));
ok('F-6①: 读取长度 = min(SAMPLE, 本地长度)，逐字节比对不变',
  /int want = \(int\) Math\.min\(\(long\) SAMPLE, out\.length\(\)\);/.test(ws)
  && /remote\[i\] != local\[i\]/.test(ws));
ok('F-6①: 已下满捷径失效时删除整份重下（调用方未改）',
  /if \(verifyEntityPrefix\(url, out, remoteLen, job\)\) \{/.test(prog)
  && /entity mismatch on already-complete path/.test(prog));

// ---- F-6②：meta.len × Content-Range 交叉核对 ----
ok('F-6②: metaLen 提升到断点块外（供 206 交叉核对）',
  /long metaLen = 0;/.test(prog) && /if \(mLen > 0\) metaLen = mLen;/.test(prog));
ok('F-6②: HEAD 失败路径 crTotal != metaLen → 残片/ meta 作废并整份重下',
  /if \(crTotal > 0 && metaLen > 0 && crTotal != metaLen\) \{[\s\S]{0,900}clearRmetaOf\(out\);[\s\S]{0,300}total = doHttpDownload\(url, out, 0, job\);/.test(prog));
ok('F-6②: 重下后从 getLen 取新总长（拿不到则按已收收口）',
  /long newLen = \(job != null\) \? job\.optLong\("getLen", -1\) : -1;/.test(prog)
  && /remoteLen = newLen;[\s\S]{0,200}metaLen = newLen;/.test(prog));
ok('F-6②: 已知总长循环内 crNow != metaLen → 残片作废并从 0 重下新实体',
  /if \(metaLen > 0 && crNow != metaLen\) \{[\s\S]{0,900}clearRmetaOf\(out\);[\s\S]{0,300}total = 0;[\s\S]{0,300}continue;/.test(prog));
ok('F-6②: 原「HEAD 与 Content-Range 不一致以后者为准」分支保留',
  /entity total mismatch \(HEAD="\s*\+ remoteLen[\s\S]{0,200}remoteLen = crNow;/.test(prog));
ok('F-6②: 断点作废（已下满核对失败 / 超长残片 / 长度变化）时重置 metaLen',
  (prog.match(/metaLen = 0;/g) || []).length >= 3,
  'count=' + (prog.match(/metaLen = 0;/g) || []).length);

// ---- F-6③：cleanupPartFiles 成对清 .rmeta + 孤儿 meta ----
ok('F-6③: 删残片成功后连带删 .rmeta（ResumeMeta.metaFile）',
  /if \(p\.delete\(\)\) \{[\s\S]{0,400}File pm = ResumeMeta\.metaFile\(p\);[\s\S]{0,160}pm\.delete\(\)/.test(cpf));
ok('F-6③: 孤儿 .rmeta 回收（宿主残片不存在才删，宿主还在则保留）',
  /if \(!ResumeMeta\.isMarker\(n\)\) continue;/.test(cpf)
  && /String host = ResumeMeta\.fileNameOf\(n\);/.test(cpf)
  && /if \(new File\(dlDir, host\)\.exists\(\)\) continue;/.test(cpf)
  && /cleaned orphan part meta: /.test(cpf));
ok('F-6③: 精确匹配 / 纯数字后缀 / 活动下载保护三条旧口径保留',
  /if \(activePartFiles\.contains\(n\)\) continue;/.test(cpf)
  && /if \(!n\.startsWith\(prefix\)\) continue;/.test(cpf)
  && /if \(suffix\.endsWith\("\.restart"\)\) \{/.test(cpf));
ok('ResumeMeta.write 兜底复制分支流关闭（try/finally）',
  /try \{ \/\/ build 161：异常时也关闭输入流/.test(rm) && /finally \{\s*\n\s*try \{ in\.close\(\); \}/.test(rm));

// ---- F-7：P159Batch1Test 发布仓布局回退 ----
ok('F-7: P159Batch1Test README 路径带发布仓干净目录回退',
  /const repoReadme = path\.join\(repoRoot, 'README\.md'\);/.test(p159)
  && /fs\.existsSync\(repoReadme\) \? repoReadme : path\.join\(root, 'README\.md'\)/.test(p159));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
