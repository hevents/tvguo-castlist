/**
 * build 158 回归（v37 评审 P0-01 / P0-02）：
 *   P0-01 空间清理「先判后删」：可回收量凑不够 required+reserve 时一个文件都不删；
 *         HLS 首轮不再按「分片数×2MB（上限 512MB）」触发清理，只守预留线，真实需求走实测外推。
 *   P0-02 取消为终态：响应头到达后 / 进入清理前 / 重试前 / 读循环 —— 命中取消立即退出，
 *         不再把「任务已取消」当普通断流重试 30 轮。
 * 配套：tests/SpaceGuardTest.java（判定函数 19 个断言）。
 *
 * 运行：node tests/P158SpaceCancelTest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const ws = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/WebServer.java'), 'utf8');
const sg = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/SpaceGuard.java'), 'utf8');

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
ok('SpaceGuard 类存在（canReach / shortfall）', /public static boolean canReach\(/.test(sg) && /public static long shortfall\(/.test(sg));

// ---- P0-01：ensureSpace 先算可回收，再决定要不要删 ----
const ensure = between(ws, 'private synchronized SpaceCheck ensureSpaceEx(long required, File exclude, long reserveOverride, JSONObject cancelJob)', 'private class Handler implements Runnable');
ok('ensureSpace 调用了 SpaceGuard.canReach', /SpaceGuard\.canReach\(avail, reclaimable, required, reserve\)/.test(ensure));
ok('canReach 的拒绝分支在任何 f.delete() 之前并直接 return false',
  ensure.indexOf('SpaceGuard.canReach(avail, reclaimable, required, reserve)') > 0
  && ensure.indexOf('SpaceGuard.canReach(avail, reclaimable, required, reserve)') < ensure.indexOf('f.delete()')
  && /return new SpaceCheck\(false, 0, 0\);/.test(ensure.slice(ensure.indexOf('SpaceGuard.canReach(avail, reclaimable, required, reserve)'), ensure.indexOf('SpaceGuard.canReach(avail, reclaimable, required, reserve)') + 700)));
ok('可回收量按 favBeforeDelete 排除收藏后累加', /if \(!favBeforeDelete\.contains\(f\.getName\(\)\)\) reclaimable \+= f\.length\(\);/.test(ensure));
ok('旧「先删后判」退出路径仍在且不再代表主要语义（删到底仍不够时）', /if \(avail - required < reserve\) \{/.test(ensure));

// ---- P0-01：HLS 首轮不再用 512MB 固定预检（build 159 F-2：三处调用均带 job 传取消） ----
ok('HLS 首轮改为 ensureSpaceEx(0, out, hlsSpaceTrigger(), job)（只守预留线 + 取消感知）', /ensureSpaceEx\(0, out, hlsSpaceTrigger\(\), job\)/.test(ws));
ok('不再有 roughNeed / 分片数×2MB 的 512MB 预检', !/roughNeed/.test(ws) && !/segs\.size\(\) \* 2L \* 1024 \* 1024/.test(ws));
ok('build 166：HLS 实测外推不再喂给 ensureSpace（只写日志/job.spaceEst，删除仅按实际写入缺口步进）',
  !/ensureSpace(?:Ex)?\(need, out/.test(ws) && /HLS space estimate \(log only\)/.test(ws) && /"spaceEst", need/.test(ws));

// ---- P0-02：取消为终态 ----
const doHttp = between(ws, 'private long doHttpDownload(String url, File out, long exist, JSONObject j) throws IOException {', 'private long downloadHls(');
ok('doHttpDownload 入口先查 jobCanceled（已取消不发新请求）',
  /throws IOException \{\s*\n\s*\/\/ build 158（v37 P0-02）[\s\S]{0,120}if \(jobCanceled\(j\)\) throw new IOException\("任务已取消（记录已删除）"\);/.test(doHttp));
{
  const iEnsure = doHttp.indexOf('ensureSpaceEx(need, target, -1, j)');
  const iGuard = doHttp.indexOf('if (jobCanceled(j)) throw new IOException("任务已取消（记录已删除）");\n            // build 166（v38 P2-04）');
  ok('ensureSpaceEx(need, target, -1, j) 前有取消复核（C01：响应头返回后、清理前；build 159 传取消任务进清理）', iGuard > 0 && iGuard < iEnsure);
}
ok('doHttpDownload 内 jobCanceled 至少 2 处（入口 + 清理前）', (doHttp.match(/jobCanceled\(j\)/g) || []).length >= 2,
  'count=' + (doHttp.match(/jobCanceled\(j\)/g) || []).length);

const prog = between(ws, 'private long downloadProgressive(String url, File out, JSONObject job) throws IOException {', 'private long probeContentLength(');
ok('downloadProgressive：重试循环顶部先查取消', /while \(total < remoteLen\) \{[\s\S]{0,260}jobCanceled\(job\)\) throw new IOException\("任务已取消（记录已删除）"\);/.test(prog));
ok('downloadProgressive：catch 里先查取消再谈重试（不再当普通断流）',
  /catch \(Exception e\) \{\s*\n\s*if \(jobCanceled\(job\)\) throw new IOException\("任务已取消（记录已删除）"\);/.test(prog));
ok('downloadProgressive：416 删残片前查取消', /if \(jobCanceled\(job\)\) throw new IOException\("任务已取消（记录已删除）"\); \/\/ build 158 P0-02：取消后不删残片、不重下/.test(prog));

const hls = between(ws, 'private long downloadHls(', 'private String[] httpGetText(');
ok('HLS 分片重试 catch：取消后不再重试本片', /if \(jobCanceled\(job\)\) throw e;/.test(hls));
ok('HLS 读循环内仍有取消检查', /if \(jobCanceled\(job\)\) throw new IOException\("任务已取消（记录已删除）"\);\s*\n\s*fos\.write/.test(hls));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
