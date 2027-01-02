/**
 * build 160 回归（v37 批次 2，119 §4.2 / 120 §6 批次 2 计划）：
 *   P1-02 Content-Range 总长解析与互校（起点/终点/总长一起解析；不一致循环补齐；
 *         无法核实仍标 partial 不报 done）
 *   P1-03 HLS 逐片实收字节数断言（0 字节 / 与 Content-Length 不符 → 重试 → 失败不发布不回填时长）
 *   P1-01 断点实体旁路 meta（.rmeta）：重启后续传先绑定实体，对不上整份重下；
 *         「已下满」捷径先核实体前缀（R03）；残片删除/发布与 meta 成对回收
 *   P2-10 m3u8 跳转后按最终响应地址（c.getURL()）解析相对路径（主清单/变体/分片）
 *   P2-05 Poller 以「已保存记录缺什么」决定是否补全元数据（Store.metaMissingFor）
 *
 * 运行：node tests/P160Batch2Test.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const ws = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/WebServer.java'), 'utf8');
const rm = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/ResumeMeta.java'), 'utf8');
const st = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/Store.java'), 'utf8');
const pl = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/Poller.java'), 'utf8');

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

// 区段
const prog = between(ws, 'private long downloadProgressive(String url, File out, JSONObject job) throws IOException {', 'private long probeContentLength(');
const doHttp = between(ws, 'private long doHttpDownload(String url, File out, long exist, JSONObject j) throws IOException {', 'private long downloadHls(');
const hls = between(ws, 'private long downloadHls(', 'private String[] httpGetText(');
const publish = between(ws, 'private void publishFile(File tmp, File target) throws IOException {', 'private long downloadHls(');
const ensure = between(ws, 'private synchronized SpaceCheck ensureSpaceEx(long required, File exclude, long reserveOverride, JSONObject cancelJob)', 'private class Handler implements Runnable');
const csp = between(ws, 'private void cleanupStaleParts()', 'private void cleanupOldBackups()');
const cancelBranch = between(ws, 'if (jobCanceled(j)) {', 'JSONObject err = new JSONObject();');
const orphan = between(ws, 'private boolean discardIfOrphaned(String id, JSONObject job, File finalOut)', 'private void cancelJob(String id)');

// ---- P1-02：Content-Range 总长解析与互校 ----
ok('P1-02: parseContentRange 完整解析（start/end/total）',
  /private static long\[\] parseContentRange\(String cr\) \{/.test(ws)
  && /return new long\[\]\{start, end, total\};/.test(ws));
ok('P1-02: 206 分支解析实体总长并写进 job（build 167：数字总长 crTotal / 未知标 crTotalUnknown）',
  /long\[\] crParts = parseContentRange\(cr\);[\s\S]{0,600}jobPut\(j, "crTotal", crTotal\);/.test(doHttp)
  && /ContentRangePolicy\.totalUnknown\(true, crTotal\)/.test(doHttp));
ok('P1-02: 区间终点与 Content-Length 互校（不一致只记日志，按实收核对）',
  /Content-Range 区间与 Content-Length 不一致/.test(doHttp));
ok('P1-02: 进度分母优先用 206 声明的实体总长（build 167：ContentRangePolicy.progressDenominator）',
  /long remote = ContentRangePolicy\.progressDenominator\(sawRange206, crTotal, need, base,/.test(doHttp));
ok('P1-02: HEAD 失败但 206 声明总长 → 转已知总长循环补齐（不把一次响应当全部）',
  /length known via Content-Range \("\s*\+ crTotal \+ "B\), fill the rest: /.test(prog)
  && /remoteLen = crTotal;/.test(prog)
  && /jobPut\(job, "lenUnknown", false\);/.test(prog));
ok('P1-02: 已知总长循环内 HEAD 与 Content-Range 不一致时以后者为准',
  /entity total mismatch \(HEAD="\s*\+ remoteLen[\s\S]{0,200}remoteLen = crNow;/.test(prog));
ok('P1-02: 无法核实总长时维持 lenUnknown（partial 不报 done）',
  /if \(job != null\) jobPut\(job, "lenUnknown", true\);/.test(prog));

// ---- P1-03：HLS 空片断言 ----
ok('P1-03: 逐片核对实收字节数（segGot 与 Content-Length 互校）',
  /long segGot = total - before;/.test(hls)
  && /if \(segGot <= 0 \|\| \(segLen > 0 && segGot != segLen\)\) \{/.test(hls));
ok('P1-03: 0 字节 / 短读不算成功——回退本片并重试',
  /lastErr = new IOException\("分片 " \+ i \+ " 实收 " \+ segGot \+ "B/.test(hls)
  && /fos\.getChannel\(\)\.truncate\(before\);[\s\S]{0,120}fos\.getChannel\(\)\.position\(before\);/.test(hls));
ok('P1-03: 重试仍失败则整任务失败（不发布、不回填时长）',
  /if \(lastErr != null\) throw lastErr;/.test(hls));
ok('P1-03: 直播快照仍不回填时长（旧口径保留）',
  /if \(durOut != null && !liveSnapshot\) durOut\[0\] = DurationProbe\.parseHlsPlaylist\(text\);/.test(hls));

// ---- P1-01：断点实体旁路 meta ----
ok('P1-01: ResumeMeta 类存在（.rmeta，write/read/isMarker/markerName/fileNameOf）',
  /static final String SUFFIX = "\.rmeta";/.test(rm)
  && /static void write\(File base, String validator, long len\)/.test(rm)
  && /static JSONObject read\(File base\)/.test(rm)
  && /static boolean isMarker\(String name\)/.test(rm)
  && /static String markerName\(String fileName\)/.test(rm)
  && /static String fileNameOf\(String markerName\)/.test(rm));
ok('P1-01: isTransientFile 隐藏 .rmeta（列表/WebDAV/统计不可见）',
  /if \(ResumeMeta\.isMarker\(name\)\) return true; \/\/ build 160/.test(ws));
ok('P1-01: 重启后续传先读旁路 meta 绑定实体',
  /JSONObject rm = ResumeMeta\.read\(out\);/.test(prog));
ok('P1-01: 长度对不上 → 整份重下（不拼接）',
  /entity length changed \("\s*\+ mLen \+ " -> "\s*\+ remoteLen[\s\S]{0,200}无法删除旧断点/.test(prog));
ok('P1-01: 旧断点无/不可信 meta → 无法绑定，整份重下（build 167：ResumePolicy.entryUsable）',
  /resume evidence missing\/untrusted — discard partial and redownload whole:/.test(prog)
  && /ResumePolicy\.entryUsable\(rm != null, mV, mK, mLen, remoteLen\)/.test(prog));
ok('P1-01: 盲续传已删除（build 167：无可信依据一律丢弃，不再维持旧行为）',
  !/维持旧「盲续传」行为/.test(prog) && !/freshV/.test(prog));
ok('P1-01: 绑定旧断点实体（If-Range + ETag 变化检查生效）',
  /jobPut\(job, "validator", mV\);/.test(prog));
ok('P1-01: 「已下满」捷径先核实体前缀（R03：不再只信 HEAD）',
  /if \(verifyEntityPrefix\(url, out, remoteLen, job\)\) \{/.test(prog)
  && /already complete \(entity verified\): /.test(prog));
ok('P1-01: verifyEntityPrefix 拉 64KB 前缀逐字节比对 + If-Range + Content-Range 起点/总长（build 161 F-6① 强化）',
  /private boolean verifyEntityPrefix\(String url, File out, long remoteLen, JSONObject job\) \{/.test(ws)
  && /c\.setRequestProperty\("Range", "bytes=0-" \+ \(SAMPLE - 1\)\);/.test(ws)
  && /c\.setRequestProperty\("If-Range", v\);/.test(ws)
  && /remote\[i\] != local\[i\]/.test(ws)
  && /if \(code != 206\) \{/.test(ws) && /crParts\[0\] != 0/.test(ws));
ok('P1-01: 下载启动即写旁路 meta（中断后可核对）',
  /writeResumeMeta\(out, job\); \/\/ build 160（P1-01）/.test(prog.slice(0, prog.indexOf('if (remoteLen <= 0)')))
  || /writeResumeMeta\(out, job\);[\s\S]{0,80}\/\/ v17: 长度探测失败时尽力下载一次/.test(prog));
ok('P1-01: 重试每轮成功后刷新旁路 meta',
  /total = doHttpDownload\(url, out, total, job\);\s*\n\s*writeResumeMeta\(out, job\);/.test(prog));
ok('P1-01: 206 带可信强 ETag/LM 而 HEAD 没拿到 → 采纳（build 167：弱 ETag 忽略）',
  /本次 206 带可信强 ETag\/LM 而此前无依据 → 采纳/.test(doHttp)
  && /String\[\] pk = EntityTrust\.pick\(conn\.getHeaderField\("ETag"\), conn\.getHeaderField\("Last-Modified"\)\);/.test(doHttp));
ok('P1-01: 实体换代重下后刷新旁路 meta（不留旧实体标识）',
  /restart download published: [\s\S]{0,300}writeResumeMeta\(out, j\);/.test(doHttp));
ok('P1-01: publishFile 成功即成对回收旁路 meta（两条成功路径）',
  (publish.match(/clearRmetaOf\(tmp\);/g) || []).length >= 2,
  'count=' + (publish.match(/clearRmetaOf\(tmp\);/g) || []).length);
ok('P1-01: 取消分支残片与 meta 成对回收',
  /clearRmetaOf\(part\);[\s\S]{0,120}clearRmetaOf\(restart\);/.test(cancelBranch));
ok('P1-01: 孤儿/取消发布分支成对回收（HLS + 普通两处）',
  (ws.match(/canceled (hls )?part delete failed[\s\S]{0,120}clearRmetaOf\(out\);/g) || []).length >= 2);
ok('P1-01: 416 / 超长残片删除时 meta 成对回收',
  /416 with unknown length[\s\S]{0,400}clearRmetaOf\(out\);/.test(prog)
  && /416 fallback: delete and redownload whole file[\s\S]{0,200}clearRmetaOf\(out\);/.test(prog)
  && /discard oversized partial:[\s\S]{0,300}clearRmetaOf\(out\);/.test(prog));
ok('P1-01: ensureSpace 清残片时连带回收 meta；残片仍在绝不单删 meta',
  /f\.getName\(\) \+ ResumeMeta\.SUFFIX/.test(ensure)
  && /ResumeMeta\.isMarker\(f\.getName\(\)\)[\s\S]{0,150}ResumeMeta\.fileNameOf\(f\.getName\(\)\)\)\.isFile\(\)\) continue;/.test(ensure));
ok('P1-01: cleanupStaleParts 同口径（残片在跟着走，孤儿 meta 24h 回收 + 成对删除）',
  /if \(ResumeMeta\.isMarker\(n\) && new File\(dlDir, ResumeMeta\.fileNameOf\(n\)\)\.isFile\(\)\) continue;/.test(csp)
  && /n \+ ResumeMeta\.SUFFIX/.test(csp));

// ---- P2-10：m3u8 跳转后按最终响应地址解析 ----
ok('P2-10: httpGetText 返回 [正文, 最终响应地址]',
  /private String\[\] httpGetText\(String url\) throws IOException \{/.test(ws)
  && /return new String\[\]\{ new String\(baos\.toByteArray\(\), "UTF-8"\), c\.getURL\(\)\.toString\(\) \};/.test(ws));
ok('P2-10: 主清单以最终响应地址为变体解析基址',
  /String\[\] got = httpGetText\(masterUrl\);/.test(hls)
  && /String baseUrl = got\[1\];/.test(hls)
  && /String\[\] vg = httpGetText\(resolveUrl\(baseUrl, first\)\);/.test(hls));
ok('P2-10: 变体同样以最终响应地址为分片基址（不再用原始请求地址）',
  /mediaUrl = vg\[1\];/.test(hls)
  && !/resolveUrl\(masterUrl, first\)/.test(hls));
ok('P2-10: 分片按变体最终地址解析（既有调用点不变，mediaUrl 语义已换）',
  /segs\.add\(resolveUrl\(mediaUrl, s\)\);/.test(hls));

// ---- P2-05：Poller 按已存记录补全元数据 ----
ok('P2-05: Store.metaMissingFor 存在（按已保存记录判断）',
  /public synchronized boolean metaMissingFor\(String url, String title, String duration, String image\) \{/.test(st));
ok('P2-05: Poller 改用已存记录口径',
  /boolean metaMissing = store\.metaMissingFor\(uri, title, duration, image\);/.test(pl));
ok('P2-05: 旧口径（看本次 SOAP 值）已移除',
  !/metaMissing = title\.isEmpty\(\) \|\| duration\.isEmpty\(\)/.test(pl));
ok('P2-05: fillAttempts 上限与 quietFill 语义保留（不改投屏时间与排序）',
  /fillAttempts < 2/.test(pl) && /quietFill = true;/.test(pl));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
