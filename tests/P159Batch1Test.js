/**
 * build 159 回归（v37 批次 1 收尾，119 核查报告 §4.2 第 1-2 步）：
 *   P2-04 普通下载读循环内周期空间守护（无总长 need=-1 也能守住预留线，与 HLS 每 5 秒守护同款）
 *   F-1   三条删除链路仅在「删除成功或文件已不存在」时清 .partial 完整性标记（删除失败不洗白）
 *   F-2   ensureSpace 取消感知：删除循环内复核 jobCanceled，命中即停（已删的仍连记录落盘）；
 *         未知长度 416 分支删残片前补取消检查（与正常分支对称）
 *   P2-12 BatchDTest 自身支持发布仓 scripts/ 布局（本文件也断言这一点）
 *   P3-05 发布仓 README 接口表与实际路由一致（favorites 四种排序、deletefull 带 id/uuid/sig、两个 POST）
 *
 * 运行：node tests/P159Batch1Test.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const ws = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/WebServer.java'), 'utf8');
const repoRoot = path.join(root, 'github_release/tvguo-castlist');
// build 161（v37 F-7）：发布仓干净检出（根目录即项目根）下没有 github_release/ 嵌套布局，
// 与 BatchDTest 同款回退：嵌套路径不存在时退回当前根目录的 README.md。
const repoReadme = path.join(repoRoot, 'README.md');
const readme = fs.readFileSync(fs.existsSync(repoReadme) ? repoReadme : path.join(root, 'README.md'), 'utf8');
const batchD = fs.readFileSync(path.join(__dirname, 'BatchDTest.js'), 'utf8');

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

// ---- P2-04：读循环周期空间守护 ----
const doHttp = between(ws, 'private long doHttpDownload(String url, File out, long exist, JSONObject j) throws IOException {', 'private long downloadHls(');
ok('P2-04: 读循环内有 lastSpaceCheck 周期守护', /long lastSpaceCheck = System\.currentTimeMillis\(\);/.test(doHttp));
ok('P2-04: 周期守护每 5 秒一次，与 HLS 同款', /if \(nowMs - lastSpaceCheck > 5000\) \{/.test(doHttp));
ok('P2-04: 守护调用 ensureSpaceEx(0, target, -1, j)（同一保护策略 + 取消感知）',
  /SpaceCheck guard = ensureSpaceEx\(0, target, -1, j\);\s*\n\s*if \(!guard\.ok\) throw new PermanentDownloadException\(spaceLowMessage\(guard, -1\)\);/.test(doHttp));
ok('P2-04: 守护位于读循环 fos.write 之后（写多少查多少）',
  doHttp.indexOf('fos.write(buf, 0, n);') > 0
  && doHttp.indexOf('if (nowMs - lastSpaceCheck > 5000)') > doHttp.indexOf('fos.write(buf, 0, n);'));
ok('P2-04: 守护失败中止下载且带真实可用空间提示',
  /throw new PermanentDownloadException\(spaceLowMessage\(guard, -1\)\);/.test(doHttp));

// ---- F-1：删除失败不清完整性标记 ----
const cascade = between(ws, 'private JSONObject performCascadeDelete(List<String> ids, String fn, JSONArray titles)', 'private JSONObject performBatchCascadeDelete');
ok('F-1: performCascadeDelete 仅 fileDeleted 才 clearPartial', /if \(fileDeleted\) clearPartial\(fn\);/.test(cascade));
const batchDel = between(ws, 'private JSONObject performBatchCascadeDelete(List<String> names, List<String> ids)', 'private String soapDlna(');
ok('F-1: performBatchCascadeDelete 仅 ok 才 clearPartial', /if \(ok\) clearPartial\(fn\);/.test(batchDel));
const orphan = between(ws, 'private boolean discardIfOrphaned(String id, JSONObject job, File finalOut)', 'private void cancelJob(String id)');
ok('F-1: discardIfOrphaned 仅成品确实不在才 clearPartial', /if \(!finalOut\.exists\(\)\) clearPartial\(finalOut\.getName\(\)\);/.test(orphan));

// ---- F-2：ensureSpace 取消感知 ----
const ensure = between(ws, 'private synchronized SpaceCheck ensureSpaceEx(long required, File exclude, long reserveOverride, JSONObject cancelJob)', 'private class Handler implements Runnable');
ok('F-2: ensureSpace 4 参签名存在（JSONObject cancelJob）', /reserveOverride, JSONObject cancelJob\) \{/.test(ws));
ok('F-2: 删除循环内复核取消，命中即 break（已删的仍走一次性落盘）',
  /if \(cancelJob != null && jobCanceled\(cancelJob\)\) \{[\s\S]{0,200}break;/.test(ensure));
ok('F-2: 旧签名保留并委托（内部调用不破坏）',
  /private synchronized boolean ensureSpace\(long required, File exclude, long reserveOverride\) \{\s*\n\s*return ensureSpaceEx\(required, exclude, reserveOverride, null\)\.ok;/.test(ws));
ok('F-2: 入口检查传取消任务（C01 窗口 + 清理中取消）',
  /SpaceCheck entrySpace = ensureSpaceEx\(need, target, -1, j\);\s*\n\s*if \(!entrySpace\.ok\) throw new PermanentDownloadException\(spaceLowMessage\(entrySpace, -1\)\);/.test(doHttp));
ok('F-2: HLS 首轮 / 5 秒守护 / 步进与预检均传 job',
  /ensureSpaceEx\(0, out, hlsSpaceTrigger\(\), job\)/.test(ws)
  && /ensureSpaceEx\(0, out, trigger, job\)/.test(ws)
  && /ensureSpaceEx\(SpaceBudget\.SPACE_STEP_BYTES, out, trigger, job\)/.test(ws));
const prog = between(ws, 'private long downloadProgressive(String url, File out, JSONObject job) throws IOException {', 'private long probeContentLength(');
ok('F-2: 未知长度 416 分支删残片前有取消检查（与正常分支对称）',
  /416 with unknown length[\s\S]{0,200}if \(jobCanceled\(job\)\) throw new IOException\("任务已取消（记录已删除）"\);[\s\S]{0,120}if \(out\.exists\(\) && !out\.delete\(\)\)/.test(prog));

// ---- P2-12：BatchDTest 兼容发布仓 scripts/ 布局 ----
ok('P2-12: BatchDTest 有 scripts/ 回退（readWs / readGbk）',
  /readWs = function/.test(batchD) && /'scripts', p\)/.test(batchD));
ok('P2-12: .bat 读取同样带 scripts/ 回退', /readGbk[\s\S]{0,400}'scripts', p\)/.test(batchD));

// ---- P3-05：发布仓 README 接口表与实际路由一致 ----
ok('P3-05: favorites 排序四种齐全', /\/api\/favorites\?sort=` \| 收藏列表（`favdate` \/ `date` \/ `name` \/ `size`）/.test(readme));
ok('P3-05: deletefull 带 id/uuid/sig 说明', /\/api\/deletefull\?id=&uuid=&sig=/.test(readme));
ok('P3-05: deletebatchfull 带 names/sig', /\/api\/deletebatchfull\?names=&sig=/.test(readme));
ok('P3-05: installapk / uploadmobile 标为 POST',
  /\| `POST \/api\/installapk`/.test(readme) && /\| `POST \/api\/uploadmobile`/.test(readme));
ok('P3-05: 不再出现错误的 deletefull?title=', !/deletefull\?title=/.test(readme));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
