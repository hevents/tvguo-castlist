/**
 * build 152 回归：v34 独立复审批次 A（只改 TV 端）。
 *
 * 覆盖：
 *   F2  (P3) panel.css 补 .clip-bulk[hidden]{display:none} —— 批量栏 hidden 失效
 *   F4  (P3) 收藏页下载按钮后台失败后永久卡死 —— 签名纳入 job_status + dlFav 兜底复位
 *   F5  (P3) 状态页上传 APK 的 XHR 无超时 —— 设 timeout 并补 ontimeout 复位
 *   F10 (P4) tvPlay / dlStart 把服务端 msg 当 HTML 解析 —— 改用 textContent
 *   N-3 (观察) status.html 的 cpuModel 未转义即 innerHTML —— 补 escHtml
 *   BUILD_NO = 152
 *
 * 运行：node tests/BatchATest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const read = function (p) { return fs.readFileSync(path.join(root, p), 'utf8'); };
const css = read('apk_project/assets/ui/panel.css');
const fav = read('apk_project/assets/ui/favorites.html');
const st = read('apk_project/assets/ui/status.html');
const js = read('apk_project/assets/ui/panel.js');
const ws = read('apk_project/src/com/tvguo/castlist/WebServer.java');

let pass = 0, fail = 0;
function ok(n, c, d) {
  if (c) { pass++; console.log('PASS ' + n + (d ? ' (' + d + ')' : '')); }
  else { fail++; console.log('FAIL ' + n + ' ' + (d || '')); }
}
/** 取出从 marker 起、到下一个 "
};" 之前的函数体 */
function block(src, marker) {
  const i = src.indexOf(marker);
  if (i < 0) return '';
  const j = src.indexOf('\n};', i);
  return j < 0 ? src.slice(i) : src.slice(i, j + 3);
}

// ---- F2: 批量栏 hidden 失效 ----
ok('F2: panel.css 有 .clip-bulk[hidden]{display:none}',
  /\.clip-bulk\[hidden\]\{display:none\}/.test(css));
ok('F2: .clip-bulk 本体仍是 inline-flex（问题根因未改）',
  /\.clip-bulk\{display:inline-flex;/.test(css));
ok('F2: index.html 仍用 bulk.hidden 控制显隐',
  /bulk\.hidden=!has/.test(read('apk_project/assets/ui/index.html')));

// ---- F4: 收藏页下载按钮后台失败后永久卡死 ----
ok('F4: 服务端 favoritesJson 透出 job_status',
  /o\.put\("job_status", jobStatus\(jobs\.get\(String\.valueOf\(r\.opt\("id"\)\)\)\)\);/.test(ws));
ok('F4: 前端签名纳入 job_status',
  /\+'#'\+\(y\.job_status\|\|''\)\+'\|'/.test(fav));
const dlFav = block(fav, 'function dlFav(a){');
ok('F4: dlFav 有兜底复位定时器', /setTimeout\(function\(\)\{if\(!a\.isConnected\)return;/.test(dlFav));
ok('F4: 兜底复位解除 data-busy 并给出可点文案',
  /a\.removeAttribute\('data-busy'\);a\.textContent='⬇ 重新下载'/.test(dlFav));

// ---- F5: 状态页上传 XHR 超时 ----
ok('F5: status.html 设 xhr.timeout', /xhr\.timeout=60000;/.test(st));
ok('F5: status.html 有 ontimeout 且复位输入框与进度条',
  /xhr\.ontimeout=function\(\)\{[\s\S]*?apkProgressReset\(\);apkInputReset\(\);\};/.test(st));

// ---- F10: 服务端 msg 不再当 HTML 解析 ----
const tvPlay = block(js, 'window.tvPlay=function(a){');
const dlStart = block(js, 'window.dlStart=function(a){');
ok('F10: tvPlay 用 textContent 赋 msg', /a\.textContent=j\.ok\?'✓ 已发送到电视':'✗ '\+\(j\.msg\|\|'失败'\);/.test(tvPlay));
ok('F10: tvPlay 不再有 innerHTML 赋值', !/a\.innerHTML/.test(tvPlay));
ok('F10: dlStart 用 textContent 赋 msg', /a\.textContent=j\.ok\?'✓ 已开始下载':'✗ '\+\(j\.msg\|\|'失败'\);/.test(dlStart));
ok('F10: dlStart 不再有 innerHTML 赋值', !/a\.innerHTML/.test(dlStart));
// 全文件口径：任何 innerHTML 赋值都不得再拼入服务端 msg（delFile/delFull 只拼固定字面量，合法）
ok('F10: 全文件无 innerHTML 拼入 j.msg', !/innerHTML[^;]*j\.msg/.test(js));
ok('F10: 失败分支补了 msg 空值兜底', /✗ '\+\(j\.msg\|\|'失败'\)/.test(tvPlay) && /✗ '\+\(j\.msg\|\|'失败'\)/.test(dlStart));

// ---- N-3: cpuModel 转义 ----
ok('N-3: status.html 有 escHtml 工具函数', /function escHtml\(s\)\{return String\(s==null\?''\:s\)\.replace/.test(st));
ok('N-3: cpuModel 经 escHtml 后再拼 innerHTML', /escHtml\(s\.cpuModel\|\|'未知'\)/.test(st));
ok('N-3: cpuModel 不再裸拼', !/\+\(s\.cpuModel\|\|'未知'\)\+' \/ '/.test(st));

// ---- BUILD_NO ----
ok('BUILD_NO = 165（跟随当前构建号）', /private static final String BUILD_NO = "170";/.test(ws));
ok('BUILD_TAG 仍由 BUILD_NO 派生', /private static final String BUILD_TAG = "build " \+ BUILD_NO;/.test(ws));

console.log('---');
console.log('BatchATest: ' + pass + ' passed / ' + fail + ' failed');
if (fail > 0) process.exit(1);
