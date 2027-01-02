/**
 * build 170 回归（v38 批次 E，131 §1.9 P3-01）：
 * 软导航后请求身份跨脚本重执行不重复 / 过期响应不得改写新页。
 *
 * 覆盖：
 *   1) 源级：panel.js 暴露 __pageEpoch / __curPageEpoch / newPageEpoch / isPageEpoch，
 *      stopOldPage 递增 __pageEpoch；manage.html / favorites.html 脚本顶部取 epoch，
 *      loadMgr/loadFav 改用 pageFetch、在函数内快照局部 myEpoch（脚本重执行重写全局 var 后
 *      旧回调仍持旧值），成功与 catch 都受 epoch/序号守卫，catch 忽略 AbortError；
 *   2) VM/DOM 行为：实跑 panel.js + manage/favorites 内联脚本两轮（软导航离开再由新脚本重入），
 *      第一轮慢请求 A 挂起，第二轮新请求 B 先回并渲染，再回放旧 A → 列表/计数/排序不得被 A 覆盖；
 *      stopOldPage 实际 abort 旧页 pageFetch 控制器；AbortError 不触发失败重试。
 *
 * 运行：node tests/P170WebNavTest.js
 */
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const root = path.join(__dirname, '..');
function rd(p) { return fs.readFileSync(path.join(root, p), 'utf8'); }
const ws = rd('apk_project/src/com/tvguo/castlist/WebServer.java');
const panel = rd('apk_project/assets/ui/panel.js');
const mgr = rd('apk_project/assets/ui/manage.html');
const fav = rd('apk_project/assets/ui/favorites.html');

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
function inlineScripts(html) {
  const out = [];
  const re = /<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)<\/script>/gi;
  let m;
  while ((m = re.exec(html))) {
    if (m[1].trim()) out.push(m[1]);
  }
  return out;
}

ok('BUILD_NO = 170', /private static final String BUILD_NO = "170";/.test(ws));

// ================= 1) 源级断言 =================
const stopOld = between(panel, 'function stopOldPage(){', "window.addEventListener('pagehide'");
ok('panel.js 声明 __pageEpoch / __curPageEpoch / newPageEpoch / isPageEpoch',
  /window\.__pageEpoch=0;window\.__curPageEpoch=0;/.test(panel)
  && /window\.newPageEpoch=function\(\)\{window\.__curPageEpoch=\+\+window\.__pageEpoch;return window\.__curPageEpoch;\};/.test(panel)
  && /window\.isPageEpoch=function\(e\)\{return e===window\.__curPageEpoch;\};/.test(panel));
ok('panel.js stopOldPage 末尾递增 __curPageEpoch（离开即作废旧页身份）',
  /window\.__curPageEpoch=\+\+window\.__pageEpoch;\s*\n\}/.test(stopOld));
ok('panel.js pageFetch / ownList 契约未变',
  /window\.pageFetch=function\(url,ownList\)\{/.test(panel)
  && /c\.abort\(\)/.test(stopOld));

ok('manage.html 脚本顶部取 mgrEpoch = newPageEpoch()',
  /var mgrEpoch = window\.newPageEpoch \? window\.newPageEpoch\(\) : 0;/.test(mgr));
const loadMgr = between(mgr, 'function loadMgr(){', 'function mgrSelAll(');
ok('manage.html loadMgr 改用 pageFetch(list/files) 且无裸 fetch(/api/list|/api/files)',
  /pageFetch\('\/api\/list'\)/.test(loadMgr)
  && /pageFetch\('\/api\/files\?sort='\+reqSort\)/.test(loadMgr)
  && !/[^a-zA-Z]fetch\('\/api\/(list|files)/.test(mgr));
ok('manage.html loadMgr 在函数内快照 myEpoch=mgrEpoch（防重执行重写全局 var）',
  /mySeq=\+\+mgrSeq,myEpoch=mgrEpoch;/.test(loadMgr));
ok('manage.html loadMgr 两个成功守卫均含 myEpoch + mySeq + 路径',
  (loadMgr.match(/if\(myEpoch!==window\.__curPageEpoch\|\|mySeq!==mgrSeq\|\|location\.pathname!=='\/manage'\)return;/g) || []).length >= 2);
ok('manage.html catch 先忽略 AbortError，再受 myEpoch/mySeq 守卫',
  /\.catch\(function\(e\)\{if\(e&&e\.name==='AbortError'\)return;\s*\nif\(myEpoch!==window\.__curPageEpoch\|\|mySeq!==mgrSeq\)return;mgrSig='';/.test(loadMgr));
ok('manage.html 保留 mgrSeq/favSeq 同等页内序号与 pagehide 自保',
  /mgrRetryTimer=null,mgrSeq=0;/.test(mgr)
  && /window\.addEventListener\('pagehide',function\(\)\{mgrSeq\+\+;\}\);/.test(mgr));

ok('favorites.html 脚本顶部取 favEpoch = newPageEpoch()',
  /var favEpoch = window\.newPageEpoch \? window\.newPageEpoch\(\) : 0;/.test(fav));
const loadFav = between(fav, 'function loadFav(){', 'loadFav();');
ok('favorites.html loadFav 改用 pageFetch(/api/favorites?sort=) 且无裸 fetch',
  /pageFetch\('\/api\/favorites\?sort='\+reqSort\)/.test(loadFav)
  && !/[^a-zA-Z]fetch\('\/api\/favorites/.test(fav));
ok('favorites.html loadFav 在函数内快照 myEpoch=favEpoch',
  /mySeq=\+\+favSeq,myEpoch=favEpoch;/.test(loadFav));
ok('favorites.html 成功守卫含 myEpoch + mySeq + 路径',
  /if\(myEpoch!==window\.__curPageEpoch\|\|mySeq!==favSeq\|\|location\.pathname!=='\/favorites'\)return;/.test(loadFav));
ok('favorites.html catch 先忽略 AbortError，再受 myEpoch/mySeq 守卫',
  /\.catch\(function\(e\)\{if\(e&&e\.name==='AbortError'\)return;\s*\nif\(myEpoch!==window\.__curPageEpoch\|\|mySeq!==favSeq\)return;favSig='';/.test(loadFav));
ok('favorites.html 仍保留 favSeq 声明与快照',
  /favRetryTimer=null,favSeq=0;/.test(fav)
  && /var reqSort=favSortBy,reqDesc=favDesc\[reqSort\],mySeq=\+\+favSeq,myEpoch=favEpoch;/.test(loadFav));

// ================= 2) VM/DOM 行为模拟 =================
function makeEl(id) {
  const el = {
    id: id, innerHTML: '', textContent: '', className: '', title: '', hidden: false,
    checked: false, value: '', parentNode: null,
    style: { setProperty: function () {} },
    classList: { add: function () {}, remove: function () {} },
    querySelector: function () { return null; },
    querySelectorAll: function () { return []; },
    getElementsByTagName: function () { return []; },
    addEventListener: function () {}, removeEventListener: function () {},
    appendChild: function (c) { if (c) c.parentNode = el; },
    removeChild: function () {},
    setAttribute: function () {}, getAttribute: function () { return ''; },
    removeAttribute: function () {}, closest: function () { return null; },
    focus: function () {}, getClientRects: function () { return []; }
  };
  return el;
}

function createEnv(pathname) {
  const elements = {};
  const winListeners = {};
  const docListeners = {};
  const timeouts = [];
  const pending = [];
  const cleared = {};
  let timerSeq = 0;

  const doc = {
    readyState: 'complete',
    activeElement: null,
    body: makeEl('body'),
    documentElement: makeEl('html'),
    getElementById: function (id) {
      if (!elements[id]) elements[id] = makeEl(id);
      return elements[id];
    },
    querySelectorAll: function () { return []; },
    querySelector: function () { return null; },
    createElement: function (tag) { return makeEl(tag); },
    addEventListener: function (type, fn, opt) {
      (docListeners[type] || (docListeners[type] = [])).push({ fn: fn, opt: opt });
    },
    removeEventListener: function () {}
  };

  function fetchStub(url, opts) {
    const entry = { url: String(url), opts: opts || {}, settled: false, aborted: false };
    entry.promise = new Promise(function (resolve, reject) {
      entry.resolve = resolve;
      entry.reject = reject;
    });
    if (entry.opts.signal) {
      entry.opts.signal.addEventListener('abort', function () { entry.aborted = true; });
    }
    pending.push(entry);
    return entry.promise;
  }

  function EventSourceStub(url) {
    this.url = url;
    this.readyState = 0;
    this.addEventListener = function () {};
    this.close = function () {};
  }

  const sandbox = {
    console: console,
    setTimeout: function (fn, ms) {
      const id = ++timerSeq;
      timeouts.push({ id: id, fn: fn, ms: ms, cleared: false });
      return id;
    },
    clearTimeout: function (id) { cleared[id] = true; for (let i = 0; i < timeouts.length; i++) if (timeouts[i].id === id) timeouts[i].cleared = true; },
    setInterval: function () { return ++timerSeq; },
    clearInterval: function (id) { cleared[id] = true; },
    fetch: fetchStub,
    EventSource: EventSourceStub,
    AbortController: AbortController,
    DOMException: DOMException,
    URL: URL,
    location: {
      pathname: pathname,
      origin: 'http://tv.local',
      href: 'http://tv.local' + pathname,
      reload: function () {}
    },
    history: { pushState: function () {} },
    scrollTo: function () {},
    alert: function () { throw new Error('alert must not be called'); },
    confirm: function () { throw new Error('confirm must not be called'); },
    document: doc,
    addEventListener: function (type, fn) {
      (winListeners[type] || (winListeners[type] = [])).push(fn);
    },
    removeEventListener: function () {}
  };
  sandbox.window = sandbox;
  sandbox.self = sandbox;
  const ctx = vm.createContext(sandbox);
  return {
    sandbox: sandbox, ctx: ctx, elements: elements, pending: pending,
    winListeners: winListeners, timeouts: timeouts
  };
}

function runScript(env, code, filename) {
  vm.runInContext(code, env.ctx, { filename: filename });
}
function runInline(env, html, filename) {
  const list = inlineScripts(html);
  for (let i = 0; i < list.length; i++) runScript(env, list[i], filename + '#' + i);
}
function leavePage(env) {
  const ls = env.winListeners['pagehide'] || [];
  for (let i = 0; i < ls.length; i++) ls[i]({ persisted: false });
}
function settle(entry, value) {
  entry.settled = true;
  entry.resolve(value);
}
function rejectEntry(entry, err) {
  entry.settled = true;
  entry.reject(err);
}
function flush() {
  return new Promise(function (r) { setImmediate(r); }).then(function () {
    return new Promise(function (r) { setImmediate(r); });
  });
}
function byUrl(env, url) {
  return env.pending.filter(function (e) { return e.url === url; });
}
function jsonResponse(data) {
  return { ok: true, status: 200, json: function () { return Promise.resolve(data); } };
}

(async function () {
  // ---- 2a) panel epoch API + stopOldPage ----
  const envE = createEnv('/manage');
  runScript(envE, panel, 'panel.js');
  ok('VM: panel.js 暴露 newPageEpoch/isPageEpoch 且新页取 1',
    (function () {
      const a = envE.sandbox.newPageEpoch();
      return a === 1 && envE.sandbox.__curPageEpoch === 1
        && envE.sandbox.isPageEpoch(1) && !envE.sandbox.isPageEpoch(0);
    })());
  leavePage(envE);
  ok('VM: pagehide→stopOldPage 递增 __curPageEpoch 使旧 epoch 失效',
    envE.sandbox.__curPageEpoch === 2 && !envE.sandbox.isPageEpoch(1));

  // ---- 2b) manage.html：慢 A 旧页 / 快 B 新页 ----
  const envM = createEnv('/manage');
  runScript(envM, panel, 'panel.js');
  runInline(envM, mgr, 'manage.html');
  let mFiles = byUrl(envM, '/api/files?sort=date');
  let mLists = byUrl(envM, '/api/list');
  ok('VM manage 首轮发出 /api/list 与 /api/files 各 1 个 pageFetch 请求',
    mFiles.length === 1 && mLists.length === 1 && !mFiles[0].settled);
  const oldFiles = mFiles[0];
  const oldList = mLists[0];

  leavePage(envM);
  ok('VM manage 软导航离开：旧页 pageFetch 控制器被 abort（两条请求均标记）',
    oldFiles.aborted === true && oldList.aborted === true);

  // 新页脚本重执行：全局 var 被重置（mgrSeq=0→1、mgrEpoch=新值），旧回调闭包仍持旧 myEpoch
  runInline(envM, mgr, 'manage.html');
  mFiles = byUrl(envM, '/api/files?sort=date');
  mLists = byUrl(envM, '/api/list');
  ok('VM manage 重入后发出第二轮请求（累计 2+2）',
    mFiles.length === 2 && mLists.length === 2);
  const newFiles = mFiles[1];
  const newList = mLists[1];

  settle(newList, jsonResponse({ totalBytes: 1000, usedBytes: 100, freeBytes: 900, downloadBytes: 50, fileCount: 1 }));
  settle(newFiles, jsonResponse([
    { name: 'B.mp4', size: 22, date: 2000, favorite: false, id: 2, partial: false }
  ]));
  await flush();
  const mgrList1 = envM.elements['mgrList'] ? envM.elements['mgrList'].innerHTML : '';
  ok('VM manage 新页 B 响应落地：列表/计数为 B',
    mgrList1.indexOf('B.mp4') >= 0 && mgrList1.indexOf('A.mp4') < 0
      && String(envM.elements['mgrCount'].textContent) === '1',
    'count=' + (envM.elements['mgrCount'] ? envM.elements['mgrCount'].textContent : '?'));

  // 旧页慢 A 响应最后到达：此时旧 mySeq(1) 与新页 mySeq(1) 相同、路径相同，
  // 只能靠局部 myEpoch(旧) !== __curPageEpoch(新) 拦住。
  settle(oldFiles, jsonResponse([
    { name: 'A.mp4', size: 11, date: 1000, favorite: true, id: 1, partial: false }
  ]));
  await flush();
  const mgrList2 = envM.elements['mgrList'].innerHTML;
  ok('VM manage 旧页慢 A 响应晚到被 epoch 守卫丢弃：仍显示 B、不是 A',
    mgrList2.indexOf('B.mp4') >= 0 && mgrList2.indexOf('A.mp4') < 0
      && String(envM.elements['mgrCount'].textContent) === '1',
    'hasA=' + (mgrList2.indexOf('A.mp4') >= 0));
  ok('VM manage 旧响应未覆盖磁盘统计（B 轮统计仍在）',
    envM.elements['manageDisk'].innerHTML.indexOf('1000B') >= 0);

  // ---- 2c) favorites.html：慢 A 旧页 / 快 B 新页 ----
  const envF = createEnv('/favorites');
  runScript(envF, panel, 'panel.js');
  runInline(envF, fav, 'favorites.html');
  let fReqs = byUrl(envF, '/api/favorites?sort=favdate');
  ok('VM favorites 首轮发出 1 个 pageFetch 请求且未完成', fReqs.length === 1 && !fReqs[0].settled);
  const oldFav = fReqs[0];
  leavePage(envF);
  ok('VM favorites 离开时旧页请求被 abort', oldFav.aborted === true);

  runInline(envF, fav, 'favorites.html');
  fReqs = byUrl(envF, '/api/favorites?sort=favdate');
  ok('VM favorites 重入后发出第二轮请求（累计 2）', fReqs.length === 2);
  const newFav = fReqs[1];
  settle(newFav, jsonResponse([
    { id: 2, uuid: 'u2', title: '新页B', file: 'b.mp4', fav_date: '2027-01-02', record_date: '2027-01-02 10:00:00',
      downloaded: false, partial: false, job_status: '', size: 0, conflict: false, site_id: 'other', duration: '' }
  ]));
  await flush();
  const favList1 = envF.elements['favList'] ? envF.elements['favList'].innerHTML : '';
  ok('VM favorites 新页 B 响应落地：列表/计数为 B',
    favList1.indexOf('新页B') >= 0 && favList1.indexOf('旧页A') < 0
      && String(envF.elements['favCount'].innerHTML) === '1 条',
    'count=' + (envF.elements['favCount'] ? envF.elements['favCount'].innerHTML : '?'));

  settle(oldFav, jsonResponse([
    { id: 1, uuid: 'u1', title: '旧页A', file: 'a.mp4', fav_date: '2027-01-01', record_date: '2027-01-01 10:00:00',
      downloaded: true, partial: false, job_status: '', size: 11, conflict: false, site_id: 'other', duration: '' }
  ]));
  await flush();
  const favList2 = envF.elements['favList'].innerHTML;
  ok('VM favorites 旧页慢 A 响应晚到被 epoch 守卫丢弃：仍显示新页B、不是旧页A',
    favList2.indexOf('新页B') >= 0 && favList2.indexOf('旧页A') < 0
      && String(envF.elements['favCount'].innerHTML) === '1 条',
    'hasA=' + (favList2.indexOf('旧页A') >= 0));

  // ---- 2d) AbortError 不触发失败占位/重试定时器 ----
  runScript(envF, 'loadFav();', 'loadFav-call');
  const reqs3 = byUrl(envF, '/api/favorites?sort=favdate');
  const abortReq = reqs3[reqs3.length - 1];
  const timesBefore = envF.timeouts.length;
  rejectEntry(abortReq, new DOMException('aborted', 'AbortError'));
  await flush();
  ok('VM favorites 当前请求 AbortError：catch 直接 return（不排重试定时器、不改列表）',
    envF.timeouts.length === timesBefore
      && envF.elements['favList'].innerHTML.indexOf('新页B') >= 0
      && envF.elements['favList'].innerHTML.indexOf('加载失败') < 0,
    'timers=' + timesBefore + '->' + envF.timeouts.length);

  // ---- 2e) 过期 epoch 的失败响应也不得排重试/写占位 ----
  const envS = createEnv('/manage');
  runScript(envS, panel, 'panel.js');
  runInline(envS, mgr, 'manage.html');
  const oldMgrReq = byUrl(envS, '/api/files?sort=date')[0];
  leavePage(envS);
  runInline(envS, mgr, 'manage.html');
  // 新页成功的 files 响应先落地
  const newMgrReq = byUrl(envS, '/api/files?sort=date')[1];
  settle(newMgrReq, jsonResponse([
    { name: '新页C.mp4', size: 33, date: 3000, favorite: false, id: 3, partial: false }
  ]));
  await flush();
  const beforeStaleErr = envS.timeouts.length;
  rejectEntry(oldMgrReq, new Error('late network error'));
  await flush();
  ok('VM manage 旧页过期 epoch 的失败响应：不排重试定时器、不改新页列表',
    envS.timeouts.length === beforeStaleErr
      && envS.elements['mgrList'].innerHTML.indexOf('新页C.mp4') >= 0
      && envS.elements['mgrList'].innerHTML.indexOf('加载失败') < 0,
    'timers=' + beforeStaleErr + '->' + envS.timeouts.length);

  console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
  if (fail > 0) process.exit(1);
})().catch(function (e) {
  console.log('FAIL VM harness exception: ' + (e && e.stack ? e.stack : e));
  process.exit(1);
});
