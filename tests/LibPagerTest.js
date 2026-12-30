/**
 * build 150 回归：播放列表分页导航按钮的两处改动。
 *
 * 被测对象：
 *   1) apk_project/assets/ui/index.html 里的 window.libPagerNav(paging) —— 关闭「分页显示（每页 50 条）」
 *      时把页首 4 个 + 页尾 4 个分页按钮置 hidden；开回来时取消 hidden。页尾「⬆ 回到顶端」与页首
 *      「📱 到页尾安装手机端」不是分页按钮，不受影响。
 *   2) WebServer.java 的页首分页按钮文案 —— 去掉「← / →」箭头，与页尾一致（上一页 / 下一页）。
 *
 * 运行（不需要 Android SDK / 浏览器）：
 *   node tests/LibPagerTest.js
 */
const fs = require('fs');
const path = require('path');
const uiDir = path.join(__dirname, '..', 'apk_project', 'assets', 'ui');
const html = fs.readFileSync(path.join(uiDir, 'index.html'), 'utf8');
const ws = fs.readFileSync(path.join(__dirname, '..', 'apk_project', 'src', 'com', 'tvguo', 'castlist', 'WebServer.java'), 'utf8');
const css = fs.readFileSync(path.join(uiDir, 'panel.css'), 'utf8');

let pass = 0, fail = 0;
function ok(n, c, d) {
  if (c) { pass++; console.log('PASS ' + n + (d ? ' (' + d + ')' : '')); }
  else { fail++; console.log('FAIL ' + n + ' ' + (d || '')); }
}

const m = html.match(/window\.libPagerNav=function\(paging\)\{[\s\S]*?\n\};/);
if (!m) { console.log('FAIL 未找到 libPagerNav 定义'); process.exit(1); }

const NAV = ['pageFirst', 'pagePrev', 'pageNext', 'pageLast', 'endFirst', 'endPrev', 'endNext', 'endLast'];
const OTHER = ['pageMobile', 'backToTop'];
const els = {};
NAV.concat(OTHER).forEach(function (id) { els[id] = { id: id, hidden: false }; });
global.window = {};
global.document = { getElementById: function (id) { return els[id] || null; } };
eval(m[0]);
const W = global.window;

ok('libPagerNav 已挂到 window', typeof W.libPagerNav === 'function');

W.libPagerNav(false);
ok('关闭分页：页首 4 个按钮全部 hidden', ['pageFirst', 'pagePrev', 'pageNext', 'pageLast'].every(function (id) { return els[id].hidden === true; }));
ok('关闭分页：页尾 4 个按钮全部 hidden', ['endFirst', 'endPrev', 'endNext', 'endLast'].every(function (id) { return els[id].hidden === true; }));
ok('关闭分页：到页尾安装手机端 / 回到顶端 不受影响', OTHER.every(function (id) { return els[id].hidden === false; }));

W.libPagerNav(true);
ok('开启分页：8 个按钮全部恢复显示', NAV.every(function (id) { return els[id].hidden === false; }));

// 元素不存在时不抛异常（#dyn 还没渲染完 / 某页没有分页条）
global.document = { getElementById: function () { return null; } };
let threw = false;
try { W.libPagerNav(false); } catch (e) { threw = true; }
ok('元素缺失时不抛异常', !threw);

// apply() 里确实调用了 libPagerNav
ok('apply() 调用 libPagerNav(libPaging)', /window\.libPagerNav\(libPaging\)/.test(html));

// CSS：.btn 是 inline-flex，[hidden] 必须被显式压回 display:none
ok('panel.css 有分页按钮 [hidden] 规则', /\.pager \.btn\[hidden\],\.list-end \.btn\[hidden\]\{display:none\}/.test(css));

// 页首按钮文案去箭头，与页尾一致
ok('页首上一页无箭头', /id=\\"pagePrev\\">上一页</.test(ws));
ok('页首下一页无箭头', /id=\\"pageNext\\">下一页</.test(ws));
ok('WebServer 不再有带箭头的分页按钮文案', !/id=\\"pagePrev\\">← 上一页</.test(ws) && !/id=\\"pageNext\\">下一页 →</.test(ws));
ok('页尾文案仍为 上一页 / 下一页', /id=\\"endPrev\\"[^>]*>上一页</.test(ws) && /id=\\"endNext\\"[^>]*>下一页</.test(ws));

console.log('---');
console.log('LibPagerTest: ' + pass + ' passed / ' + fail + ' failed');
if (fail > 0) process.exit(1);
