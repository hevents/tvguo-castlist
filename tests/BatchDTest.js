/**
 * build 154 回归：v34 独立复审批次 D（观察项 + 脚本收尾）。
 *
 * 覆盖：
 *   F6  (P4) NOTIFY 监听双窗口 —— 引入监听代次号，旧代次不得再处理任何 NOTIFY 包
 *   N-1 (观察) Poller.soap 把 4xx/5xx 当「不可达」→ 误触发重新发现 + 退订重订
 *   N-2 (观察) setFavoriteBatch 重复 id 导致 count 虚高 + 回滚覆盖不全
 *   S9  (P4) 电视果6-开启WebDAV.bat 不校验 net start 结果就打印「完成。」
 *   S10 (P4) tvguo-open_panel.ps1 找不到设备时以退出码 0 结束
 *   BUILD_NO = 154
 *
 * 运行：node tests/BatchDTest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const read = function (p) { return fs.readFileSync(path.join(root, p), 'utf8'); };
/** build 159（v37 P2-12）：电脑端脚本在工作区位于根目录、在发布仓位于 scripts/ 子目录。
 *  两处回退——干净检出发布仓后直接跑本测试不再 ENOENT（tests 与源码在两个仓里同文件）。 */
const readWs = function (p) {
  try { return fs.readFileSync(path.join(root, p), 'utf8'); }
  catch (e) { return fs.readFileSync(path.join(root, 'scripts', p), 'utf8'); }
};
/** .bat 是 GBK 编码（chcp 936），按 GBK 解码；Node 缺 ICU 时退回 latin1（只断言 ASCII 部分）。
 *  build 159（P2-12）：同样带 scripts/ 回退。 */
function readGbk(p) {
  let buf;
  try { buf = fs.readFileSync(path.join(root, p)); }
  catch (e) { buf = fs.readFileSync(path.join(root, 'scripts', p)); }
  try { return new TextDecoder('gbk').decode(buf); }
  catch (e) { return buf.toString('latin1'); }
}
const dlna = read('apk_project/src/com/tvguo/castlist/DlnaLocator.java');
const poller = read('apk_project/src/com/tvguo/castlist/Poller.java');
const store = read('apk_project/src/com/tvguo/castlist/Store.java');
const ws = read('apk_project/src/com/tvguo/castlist/WebServer.java');
const webdavBat = readGbk('电视果6-开启WebDAV.bat');
const openBat = readGbk('电视果6-打开面板.bat');
const openPs1 = readWs('tvguo-open_panel.ps1');

let pass = 0, fail = 0;
function ok(n, c, d) {
  if (c) { pass++; console.log('PASS ' + n + (d ? ' (' + d + ')' : '')); }
  else { fail++; console.log('FAIL ' + n + ' ' + (d || '')); }
}
/** 取出从 marker 起、到下一个 "\n};" 之前的函数体 */
function block(src, marker) {
  const i = src.indexOf(marker);
  if (i < 0) return '';
  const j = src.indexOf('\n};', i);
  return j < 0 ? src.slice(i) : src.slice(i, j + 3);
}

// ---- F6: NOTIFY 监听代次号 ----
ok('F6: DlnaLocator 有 notifyGen 代次字段', /private long notifyGen = 0;/.test(dlna));
ok('F6: 有 bumpNotifyGen()（开启新代次）', /private long bumpNotifyGen\(\)/.test(dlna));
ok('F6: 有 notifyGenSnapshot()（读取当前代次）', /private long notifyGenSnapshot\(\)/.test(dlna));
ok('F6: start() 先 bump 再启动监听', /final long gen = bumpNotifyGen\(\);/.test(dlna)
  && /listenNotify\(gen\)/.test(dlna));
ok('F6: listenNotify 带代次参数', /private void listenNotify\(long gen\)/.test(dlna));
ok('F6: 外层循环校验代次', /while \(!stopping && !Thread\.currentThread\(\)\.isInterrupted\(\) && notifyGenSnapshot\(\) == gen\)/.test(dlna));
ok('F6: 内层循环校验代次', /isInterrupted\(\) && notifyGenSnapshot\(\) == gen\) \{\s*try \{\s*DatagramPacket p = new DatagramPacket/.test(dlna));
ok('F6: receive() 之后立刻丢弃旧代次的包', /ms\.receive\(p\);\s*\/\/ build 154 \(F6\)[\s\S]{0,220}?if \(notifyGenSnapshot\(\) != gen\) break;/.test(dlna));
ok('F6: 旧代次不再重绑端口', /if \(notifyGenSnapshot\(\) != gen\) break;/.test(dlna));
ok('F6: 不再有无参 listenNotify() 调用', !/listenNotify\(\)/.test(dlna));

// ---- N-1: SOAP 状态码分流 ----
const soap = block(poller, 'private String soap(String action) {');
ok('N-1: 先读 HTTP 状态码', /int code = conn\.getResponseCode\(\);/.test(soap));
ok('N-1: 4xx/5xx 走 getErrorStream', /InputStream is = \(code >= 400\) \? conn\.getErrorStream\(\) : conn\.getInputStream\(\);/.test(soap));
ok('N-1: 错误状态分支调 logServiceError', /if \(code >= 400\) \{[\s\S]{0,200}?logServiceError\(action, code\);/.test(soap));
ok('N-1: 错误状态分支不触发 invalidate', !/if \(code >= 400\) \{[\s\S]{0,300}?locator\.invalidate\(\)/.test(soap));
ok('N-1: 真不可达（catch）仍触发 invalidate', /catch \(Exception e\) \{[\s\S]{0,300}?locator\.invalidate\(\);/.test(soap));
ok('N-1: 有 logServiceError 方法（与不可达分开节流）', /private void logServiceError\(String action, int code\)/.test(poller));
ok('N-1: logServiceError 不调用 invalidate', !/private void logServiceError[\s\S]{0,400}?locator\.invalidate\(\)/.test(poller));

// ---- N-2: 批量收藏去重 + 回滚覆盖 ----
const batch = block(store, 'public synchronized List<String> setFavoriteBatch(List<String> ids, boolean on) {');
ok('N-2: 按 id 去重', /Set<String> seen = new HashSet<String>\(\);/.test(batch) && /!seen\.add\(id\)\) continue;/.test(batch));
ok('N-2: 先登记再改（异常也在回滚范围内）',
  batch.indexOf('touched.add(o);') > 0 && batch.indexOf('touched.add(o);') < batch.indexOf('o.put("favorite", on);'));
ok('N-2: 回滚仍倒序恢复', /for \(int k = touched\.size\(\) - 1; k >= 0; k--\)/.test(store));
ok('N-2: 回滚同时恢复 favorite 与 fav_date',
  /o\.put\("favorite", oldFav\.get\(k\)\);\s*o\.put\("fav_date", oldDate\.get\(k\)\);/.test(store));

// ---- S9: WebDAV bat 校验 net start 结果 ----
ok('S9: bat 仍执行 net start WebClient', /net start WebClient >nul 2>&1/.test(webdavBat));
ok('S9: net start 后有 errorlevel 判定', /net start WebClient >nul 2>&1\r\nif errorlevel 1 \(/.test(webdavBat));
ok('S9: 失败分支给出明确提示', /WebClient[^\r\n]*失败/.test(webdavBat));
ok('S9: 失败分支以非 0 退出', /if errorlevel 1 \([\s\S]*?exit \/b 1/.test(webdavBat));
ok('S9: 「完成。」只在成功分支打印', webdavBat.indexOf('if errorlevel 1 (') < webdavBat.indexOf('echo       完成。'));

// ---- S10: open_panel 找不到设备时退出码非 0 ----
ok('S10: ps1 用 exit 2 结束', /exit 2/.test(openPs1));
ok('S10: ps1 不再用 return 结束（找不到设备的分支）',
  !/Write-Host 'TV box not found[^\n]*\n\s*return/.test(openPs1));
ok('S10: 调用方 bat 按 errorlevel 提示', /if errorlevel 2 \(/.test(openBat));

// ---- BUILD_NO ----
ok('BUILD_NO = 162', /private static final String BUILD_NO = "162";/.test(ws));
ok('BUILD_TAG 仍由 BUILD_NO 派生', /private static final String BUILD_TAG = "build " \+ BUILD_NO;/.test(ws));

console.log('---');
console.log('BatchDTest: ' + pass + ' passed / ' + fail + ' failed');
if (fail > 0) process.exit(1);
