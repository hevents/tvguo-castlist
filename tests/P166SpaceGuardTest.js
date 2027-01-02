/**
 * build 166 回归（v38 批次 A / P0-01 + P2-04 + 观察 1）：空间决策改为「实际写入缺口」。
 *   P0-01：HLS 不再把外推估算 need 传给 ensureSpace（只记日志 / job.spaceEst 提示）；
 *          读循环按写入量步进守卫（SPACE_STEP_BYTES=8MiB）+ 循环结束尾部复核；
 *   P2-04：doHttpDownload 入口步进预检 + 读循环写入量阈值 + 发布前 ensureSpace(0) 收尾；
 *   观察 1：ensureSpaceEx 返回实际删除数，文案按 deletedFiles 区分（0 时不得称已清理）。
 * 配套：tests/SpaceBudgetTest.java（纯逻辑 + H 组真实写入序列回放）。
 *
 * 运行：node tests/P166SpaceGuardTest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const ws = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/WebServer.java'), 'utf8');
const sb = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/SpaceBudget.java'), 'utf8');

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

ok('BUILD_NO = 166', /private static final String BUILD_NO = "170";/.test(ws));

// ---- SpaceBudget 纯类 ----
ok('SpaceBudget.SPACE_STEP_BYTES = 8 MiB 常量',
  /public static final long SPACE_STEP_BYTES = 8L \* 1024 \* 1024;/.test(sb));
ok('SpaceBudget.stepDue / nextStepNeed / lowSpaceMessage 存在',
  /public static boolean stepDue\(/.test(sb) && /public static long nextStepNeed\(/.test(sb)
  && /public static String lowSpaceMessage\(/.test(sb));
ok('lowSpaceMessage deletedFiles<=0 分支含「未删除任何旧文件」且不含「已清理」',
  /deletedFiles <= 0/.test(sb) && /未删除任何旧文件/.test(sb)
  && /return "空间不足：可用 " \+ availText \+ "，低于预留线 " \+ reserveText\s*\n?\s*\+ "，可回收空间不足；未删除任何旧文件";/.test(sb));
ok('lowSpaceMessage deletedFiles>0 分支含「已清理 N 个」',
  /"空间不足：已清理 " \+ deletedFiles \+ " 个未收藏旧文件及对应历史后仍不足/.test(sb));

// ---- ensureSpaceEx 与旧签名包装 ----
const ens = between(ws, 'private synchronized SpaceCheck ensureSpaceEx(long required', 'private class Handler implements Runnable');
ok('ensureSpaceEx 返回 SpaceCheck（ok/deletedFiles/deletedRecords）',
  /private static final class SpaceCheck \{\s*\n\s*final boolean ok;\s*\n\s*final int deletedFiles;\s*\n\s*final int deletedRecords;/.test(ws));
ok('旧 ensureSpace 三签名均为 return ensureSpaceEx(...).ok 薄包装',
  /private synchronized boolean ensureSpace\(long required, File exclude\) \{\s*\n\s*return ensureSpaceEx\(required, exclude, -1, null\)\.ok;/.test(ws)
  && /private synchronized boolean ensureSpace\(long required, File exclude, long reserveOverride\) \{\s*\n\s*return ensureSpaceEx\(required, exclude, reserveOverride, null\)\.ok;/.test(ws)
  && /private synchronized boolean ensureSpace\(long required, File exclude, long reserveOverride, JSONObject cancelJob\) \{\s*\n\s*return ensureSpaceEx\(required, exclude, reserveOverride, cancelJob\)\.ok;/.test(ws));
ok('ensureSpaceEx 删除成功计入 deletedFiles（if (f.delete()) 内 deletedFiles++）',
  /if \(f\.delete\(\)\) \{\s*\n\s*deletedFiles\+\+;/.test(ens));
ok('ensureSpaceEx 批量落盘成功计入 deletedRecords = n',
  /if \(n > 0\) \{\s*\n\s*deletedRecords = n;/.test(ens));
ok('ensureSpaceEx 删前拒绝（canReach）返回 0 删除并直接返回',
  /return new SpaceCheck\(false, 0, 0\);/.test(ens));
ok('ensureSpaceEx 仍保留 SpaceGuard.canReach 先判后删',
  ens.indexOf('SpaceGuard.canReach(avail, reclaimable, required, reserve)') > 0
  && ens.indexOf('SpaceGuard.canReach(avail, reclaimable, required, reserve)') < ens.indexOf('f.delete()'));
ok('ensureSpaceEx 结尾不足返回 (false, deletedFiles, deletedRecords)',
  /if \(avail - required < reserve\) \{[\s\S]{0,200}return new SpaceCheck\(false, deletedFiles, deletedRecords\);/.test(ens));
ok('spaceLowMessage 经 SpaceBudget.lowSpaceMessage 生成文案（传实际 deletedFiles）',
  /SpaceBudget\.lowSpaceMessage\(sc\.deletedFiles, fmtSize\(freeBytes\(\)\), fmtSize\(reserveLine\(reserveOverride\)\)\)/.test(ws));

// ---- HLS：去掉外推 ensureSpace(need)；步进守卫 + 尾部复核 ----
const hls = between(ws, 'private long downloadHls(', 'private String[] httpGetText(');
ok('HLS 不再把外推 need 传给 ensureSpace（0 处 ensureSpace(need / HlsSpace.estimateRemaining 进入 ensureSpace）',
  !/ensureSpace\(need,/.test(hls)
  && !/ensureSpaceEx\(need,/.test(hls)
  && /HlsSpace\.estimateRemaining\(sampleSum, sampleCount, remaining\)/.test(hls));
ok('HLS 估算仅写日志 + job.spaceEst 提示（log only）',
  /HLS space estimate \(log only\)/.test(hls) && /jobPut\(job, "spaceEst", need\)/.test(hls));
ok('HLS 首轮 ensureSpaceEx(0, out, hlsSpaceTrigger(), job) + 按删除数文案',
  /SpaceCheck firstSpace = ensureSpaceEx\(0, out, hlsSpaceTrigger\(\), job\);/.test(hls)
  && /if \(!firstSpace\.ok\) throw new IOException\(spaceLowMessage\(firstSpace, hlsSpaceTrigger\(\)\)\);/.test(hls));
ok('HLS 5 秒守护用 ensureSpaceEx + spaceLowMessage',
  /SpaceCheck guard = ensureSpaceEx\(0, out, trigger, job\);/.test(hls)
  && /throw new IOException\(spaceLowMessage\(guard, trigger\)/.test(hls));
ok('HLS 读循环累计 sinceCheck 并在 stepDue 时 ensureSpaceEx(SPACE_STEP_BYTES)',
  /long sinceCheck = 0;/.test(hls)
  && /sinceCheck \+= n;\s*\n\s*if \(SpaceBudget\.stepDue\(sinceCheck\)\) \{\s*\n\s*sinceCheck = 0;\s*\n\s*SpaceCheck step = ensureSpaceEx\(SpaceBudget\.SPACE_STEP_BYTES, out, trigger, job\);/.test(hls));
ok('HLS 请求头阶段按 segLen 预检 nextStepNeed（上限 STEP）',
  /SpaceCheck segPre = ensureSpaceEx\(SpaceBudget\.nextStepNeed\(segLen\), out, trigger, job\);/.test(hls));
ok('HLS 空间不足为不可重试错误（catch 里 PermanentDownloadException 直接抛出）',
  /if \(e instanceof PermanentDownloadException\) throw e; \/\/ build 166/.test(hls));
ok('HLS 循环结束尾部 ensureSpaceEx(0, ...) 复核（在 fos.close 之前）',
  hls.indexOf('SpaceCheck tail = ensureSpaceEx(0, out, trigger, job);') > 0
  && hls.indexOf('SpaceCheck tail = ensureSpaceEx(0, out, trigger, job);') < hls.indexOf('} finally {\n            fos.close();'));

// ---- doHttpDownload：入口步进预检 + 读循环步进阈值 + 发布前收尾 ----
const doHttp = between(ws, 'private long doHttpDownload(String url, File out, long exist, JSONObject j) throws IOException {', 'private long downloadHls(');
ok('doHttpDownload 入口 ensureSpaceEx(need, target, -1, j) + 文案（删除数分支）',
  /SpaceCheck entrySpace = ensureSpaceEx\(need, target, -1, j\);/.test(doHttp)
  && /if \(!entrySpace\.ok\) throw new PermanentDownloadException\(spaceLowMessage\(entrySpace, -1\)\);/.test(doHttp)
  && !/if \(!ensureSpace\(need, target, -1, j\)\)/.test(doHttp));
ok('doHttpDownload 读循环前先建立下一整步余量 ensureSpaceEx(SPACE_STEP_BYTES)',
  /SpaceCheck step0 = ensureSpaceEx\(SpaceBudget\.SPACE_STEP_BYTES, target, -1, j\);/.test(doHttp)
  && /if \(!step0\.ok\) throw new PermanentDownloadException\(spaceLowMessage\(step0, -1\)\);/.test(doHttp));
ok('doHttpDownload 读循环按写入量 sinceCheck 步进（不再只靠 5 秒）',
  /sinceCheck \+= n;\s*\n\s*if \(SpaceBudget\.stepDue\(sinceCheck\)\) \{\s*\n\s*sinceCheck = 0;\s*\n\s*SpaceCheck step = ensureSpaceEx\(SpaceBudget\.SPACE_STEP_BYTES, target, -1, j\);/.test(doHttp));
ok('doHttpDownload 5 秒守护改用 ensureSpaceEx + 按删除数文案',
  /SpaceCheck guard = ensureSpaceEx\(0, target, -1, j\);/.test(doHttp)
  && /if \(!guard\.ok\) throw new PermanentDownloadException\(spaceLowMessage\(guard, -1\)\);/.test(doHttp)
  && !/低于预留线且可清理空间不够——下载中止/.test(doHttp));
ok('doHttpDownload 发布前收尾：fos.flush() 之后 ensureSpaceEx(0) + 未发布错误',
  (function () {
    const iFlush = doHttp.indexOf('fos.flush();');
    const iTail = doHttp.indexOf('SpaceCheck tailSpace = ensureSpaceEx(0, target, -1, j);');
    const iFail = doHttp.indexOf('空间不足：写入完成但可用空间低于预留线，未发布');
    const iPub = doHttp.indexOf('if (restart) {\n                    fos.close();');
    return iFlush > 0 && iTail > iFlush && iFail > iTail && iPub > iFail;
  })());
ok('doHttpDownload 收尾检查放在 restart publishFile 之前',
  doHttp.indexOf('SpaceCheck tailSpace = ensureSpaceEx(0, target, -1, j);') < doHttp.indexOf('publishFile(target, out);'));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
