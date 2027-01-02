/**
 * build 164 回归（v37 批次 D，123 计划批次 D）——网页层 5 项：
 *   P2-09 index.html 批量删除 500 条上限改为按「列表当前显示顺序」取前 500（libBatchIds）
 *   P3-01 manage.html loadMgr 加请求序号守卫 mgrSeq（同 favorites.html 的 favSeq）+ 排序键快照
 *         （build 170 起同步为 pageFetch + 页面 epoch 局部快照 myEpoch 守卫）
 *   P3-02 index.html 进度轮询 .catch 不再一次失败就停：有限退避重试（1s→2s→4s 封顶 5s，最多 8 次）
 *   P3-03 搜索「#编号」命中：WebServer 渲染 data-search 补「 #id」（与手机端 SearchFilter.haystack 同口径）
 *   P3-04 manage.html 批删 409 提示剩余批次数 bs.length-j+1
 *
 * 运行：node tests/P164WebBatchTest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
function rd(p) { return fs.readFileSync(path.join(root, p), 'utf8'); }
const ws = rd('apk_project/src/com/tvguo/castlist/WebServer.java');
const idx = rd('apk_project/assets/ui/index.html');
const mgr = rd('apk_project/assets/ui/manage.html');
const sf = rd('mobile_apk_project/src/com/tvguo/castlist/mobile/SearchFilter.java');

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
function extract(name) {
  const re = new RegExp('window\\.' + name + '=function\\([^)]*\\)\\{[\\s\\S]*?\\n\\};');
  const m = idx.match(re);
  if (!m) { console.log('FAIL 未找到 window.' + name); return ''; }
  return m[0];
}

ok('BUILD_NO = 165', /private static final String BUILD_NO = "170";/.test(ws));

// ================= P2-09 =================
const delSel = between(idx, 'window.libDelSel=function(){', '/* build 136: 分页导航');
ok('P2-09: 新增 window.libBatchIds（按 #clipList .rpick 的 DOM 显示顺序收集已勾选 id）',
  /window\.libBatchIds=function\(\)\{/.test(idx)
  && /document\.querySelectorAll\('#clipList \.rpick'\)/.test(between(idx, 'window.libBatchIds=function(){', 'window.libDelSel=function(){'))
  && /if\(window\.libPicked\[v\]\)out\.push\(v\);/.test(idx));
ok('P2-09: libPicked 中 DOM 不存在的 id 兜底补在末尾（不漏删）',
  /if\(window\.libPicked\.hasOwnProperty\(k\)&&out\.indexOf\(k\)<0\)out\.push\(k\);/.test(idx));
ok('P2-09: libDelSel 改用 libBatchIds 取提交集合，不再按 id 降序排序',
  delSel.length > 300 && /var ids=window\.libBatchIds\(\);/.test(delSel)
  && !/ids\.sort\(function\(a,b\)\{return Number\(b\)-Number\(a\);\}\)/.test(delSel));
ok('P2-09: 保留 500 上限，超限提示改为「列表当前显示顺序」',
  /var dropped=0;\nif\(ids\.length>500\)\{\ndropped=ids\.length-500;ids=ids\.slice\(0,500\);\}/.test(delSel)
  && /本次按列表当前显示顺序只处理前 500 条/.test(delSel));

// 行为：用极简 DOM 桩实跑 libBatchIds / libDelSel
(function () {
  const boxes = [];
  global.document = { querySelectorAll: function (sel) { return sel === '#clipList .rpick' ? boxes : []; },
    getElementById: function () { return null; } };
  global.window = { libPicked: {} };
  let captured = '';
  function chain() { return { then: function () { return chain(); }, catch: function () { return chain(); } }; }
  global.showToast = function () {};
  global.pageFetch = function (u) { captured = u; return chain(); };
  const W = global.window;
  eval(extract('libBatchIds'));
  eval(extract('libDelSel'));
  boxes.length = 0; boxes.push({ value: '5' }, { value: '2' }, { value: '8' });
  W.libPicked = { '5': 1, '2': 1, '8': 1 };
  W.libDelSel();
  let sent = decodeURIComponent(captured.split('?')[1].split('&')[0]).replace(/^ids=/, '').split(',');
  ok('P2-09 行为: 提交顺序 = DOM 显示顺序（5,2,8），非 id 数值序', sent.join(',') === '5,2,8', sent.join(','));
  W.libPicked = { '8': 1, '5': 1, '99': 1 };
  W.libDelSel();
  sent = decodeURIComponent(captured.split('?')[1].split('&')[0]).replace(/^ids=/, '').split(',');
  ok('P2-09 行为: 幽灵 id 兜底补末', sent.join(',') === '5,8,99', sent.join(','));
  boxes.length = 0;
  for (let i = 800; i >= 1; i--) boxes.push({ value: String(i) });
  W.libPicked = {};
  for (let i = 1; i <= 800; i++) W.libPicked[String(i)] = 1;
  W.libDelSel();
  sent = decodeURIComponent(captured.split('?')[1].split('&')[0]).replace(/^ids=/, '').split(',');
  ok('P2-09 行为: 800 条按显示顺序截前 500（首 800 末 301）', sent.length === 500 && sent[0] === '800' && sent[499] === '301',
    'len=' + sent.length + ' 首=' + sent[0] + ' 末=' + sent[499]);
})();

// ================= P3-01 =================
const loadMgr = between(mgr, 'function loadMgr(){', 'function mgrSelAll(');
ok('P3-01: mgrSeq 计数器有初始声明', /mgrRetryTimer=null,mgrSeq=0;/.test(mgr));
ok('P3-01: loadMgr 发请求时快照排序键/方向/epoch 并取 mySeq=++mgrSeq',
  /var reqSort=mgrSortBy,reqDesc=mgrDesc\[reqSort\],mySeq=\+\+mgrSeq,myEpoch=mgrEpoch;/.test(loadMgr));
ok('P3-01: /api/files 请求经 pageFetch 且渲染用快照（reqSort/reqDesc）',
  /pageFetch\('\/api\/files\?sort='\+reqSort\)/.test(loadMgr)
  && /var srvDesc=\(reqSort==='date'\);if\(reqDesc!==srvDesc\)d\.reverse\(\);/.test(loadMgr)
  && !/\/api\/files\?sort='\+mgrSortBy/.test(mgr) && !/mgrDesc\[mgrSortBy\]/.test(mgr));
ok('P3-01: 旧响应丢弃（epoch 快照 / mySeq!==mgrSeq 或已离开 /manage 直接 return）',
  (loadMgr.match(/if\(myEpoch!==window\.__curPageEpoch\|\|mySeq!==mgrSeq\|\|location\.pathname!=='\/manage'\)return;/g) || []).length >= 2,
  'count=' + (loadMgr.match(/if\(myEpoch!==window\.__curPageEpoch\|\|mySeq!==mgrSeq\|\|location\.pathname!=='\/manage'\)return;/g) || []).length);
ok('P3-01: catch 忽略 AbortError 且失败重试受 epoch/序号守卫',
  /\}\)\.catch\(function\(e\)\{if\(e&&e\.name==='AbortError'\)return;\nif\(myEpoch!==window\.__curPageEpoch\|\|mySeq!==mgrSeq\)return;mgrSig='';/.test(loadMgr));
ok('P3-01: 离开页面作废在途请求（pagehide 递增 mgrSeq）',
  /window\.addEventListener\('pagehide',function\(\)\{mgrSeq\+\+;\}\);/.test(mgr));

// ================= P3-02 =================
const poll = between(idx, 'function stopDownloadProgress(){', 'var es=new EventSource');
ok('P3-02: 进度轮询 .catch 不再无条件 stopDownloadProgress()',
  poll.length > 500 && !/\}\)\.catch\(function\(\)\{stopDownloadProgress\(\);\}\);\}/.test(poll));
ok('P3-02: 失败时有限退避重试：1s→2s→4s 封顶 5s，最多 8 次',
  /var n=\(window\.__dlBackoff\|\|0\)\+1;/.test(poll)
  && /if\(n>8\)\{stopDownloadProgress\(\);return;\}/.test(poll)
  && /window\.__dlBackoff=n;window\.__dlRetryAt=Date\.now\(\)\+Math\.min\(5000,1000\*Math\.pow\(2,n-1\)\);/.test(poll));
ok('P3-02: 仅离开首页或已无进度条时才停',
  /if\(location\.pathname!=='\/'\|\|!document\.querySelector\('\.clip-download'\)\)\{stopDownloadProgress\(\);return;\}/.test(poll));
ok('P3-02: 退避窗口内跳过本轮查询（位于 pageFetch 之前），成功一次即清零退避',
  (function () {
    const iGuard = poll.indexOf("if(window.__dlRetryAt&&Date.now()<window.__dlRetryAt)return;");
    const iFetch = poll.indexOf("pageFetch('/api/jobs')");
    const iReset = poll.indexOf("if(location.pathname!=='/')return;window.__dlBackoff=0;window.__dlRetryAt=0;");
    return iGuard > 0 && iFetch > iGuard && iReset > iFetch;
  })());
ok('P3-02: stop/start 均重置退避状态；start 仍 1s 定时并登记 __pageTimers',
  /window\.__dlTimer=null;\}\nwindow\.__dlBackoff=0;window\.__dlRetryAt=0;\}/.test(poll)
  && /if\(!document\.querySelector\('\.clip-download'\)\)return;window\.__dlBackoff=0;window\.__dlRetryAt=0;pollDownloadProgress\(\);/.test(poll)
  && /window\.__dlTimer=setInterval\(pollDownloadProgress,1000\);/.test(poll));

// ================= P3-03 =================
ok('P3-03: WebServer 渲染 data-search 补「 #id」',
  /r\.optString\("record_date", ""\) \+ " " \+ id \+ " #" \+ id\);/.test(ws));
ok('P3-03: 手机端 SearchFilter.haystack 本就带 #编号（两端同口径）',
  /sb\.append\("#"\)\.append\(r\.optInt\("id", -1\)\)/.test(sf));
ok('P3-03: 网页两处过滤（libCounts / apply）同用 data-search 小写 indexOf',
  /if\(q&&el\.getAttribute\('data-search'\)\.toLowerCase\(\)\.indexOf\(q\)<0\)continue;/.test(idx)
  && /if\(!q\|\|el\.getAttribute\('data-search'\)\.toLowerCase\(\)\.indexOf\(q\)>=0\)\{/.test(idx));
(function () {
  // 行为：data-search 带 #id 后，搜「#12」命中（旧串只有裸 12）
  function clip(s, dl) { return { className: 'clip', getAttribute: function (k) {
    if (k === 'data-search') return s; if (k === 'data-dl') return dl; return ''; } }; }
  global.window = { libQuery: '' };
  eval(extract('libCounts'));
  const W = global.window;
  W.libFilter = 'all'; W.libPicked = {};
  const list = [clip('某标题 site_a 2026-12-06 12 #12', '0'), clip('另一个 site_b 2026-11-05 7 #7', '0')];
  ok('P3-03 行为: 搜「#12」只命中 #12', W.libCounts(list, '#12')[0] === 1, JSON.stringify(W.libCounts(list, '#12')));
  ok('P3-03 行为: 搜「12」仍命中 #12', W.libCounts(list, '12')[0] === 1, JSON.stringify(W.libCounts(list, '12')));
})();

// ================= P3-04 =================
ok('P3-04: 批删 409 剩余批次数 = bs.length-j+1（j 已自增，含当前失败批）',
  /剩余 '\+\(bs\.length-j\+1\)\+' 批因列表更新未执行/.test(mgr)
  && !/剩余 '\+\(bs\.length-j\)\+' 批因列表更新未执行/.test(mgr));

// ================= 通用 =================
const uiDir = path.join(root, 'apk_project/assets/ui');
const pages = fs.readdirSync(uiDir).filter(f => f.endsWith('.html'));
ok('网页 5 个主要页面均无 alert( 调用',
  ['index.html', 'manage.html', 'favorites.html', 'status.html', 'mobile.html', 'panel.css'].length > 0
  && pages.every(f => !/\balert\(/.test(fs.readFileSync(path.join(uiDir, f), 'utf8'))), pages.join(','));
ok('index.html / manage.html 括号平衡',
  (idx.match(/\(/g) || []).length === (idx.match(/\)/g) || []).length
  && (mgr.match(/\(/g) || []).length === (mgr.match(/\)/g) || []).length);

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
