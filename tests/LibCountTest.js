/**
 * build 138 回归：网页端筛选下拉的实时计数（window.libCounts）。
 *
 * 被测对象 = apk_project/assets/ui/index.html 里的
 *   window.libCounts(list,q) —— 按当前关键词口径统计 {全部, 已下载, 未下载} 三档条数
 *
 * 用 Node + 极简 DOM 桩求值（不依赖浏览器 / Android SDK）。
 * 运行：
 *   node tests/LibCountTest.js
 */
const fs = require('fs');
const path = require('path');
const target = process.argv[2] || path.join(__dirname, '..', 'apk_project', 'assets', 'ui', 'index.html');
const html = fs.readFileSync(target, 'utf8');

function extract(name) {
  const re = new RegExp('window\\.' + name + '=function\\([^)]*\\)\\{[\\s\\S]*?\\n\\};');
  const m = html.match(re);
  if (!m) { console.log('FAIL 未找到 ' + name + ' 定义（' + target + '）'); process.exit(1); }
  return m[0];
}

function clip(search, dl) {
  return { className: 'clip', getAttribute: function (k) {
    if (k === 'data-search') return search;
    if (k === 'data-dl') return dl;
    return '';
  } };
}

global.window = { libQuery: '' };
eval(extract('libCounts'));
eval(extract('libFilterOk'));
const W = global.window;

let pass = 0, fail = 0;
function ok(n, c, d) { if (c) { pass++; console.log('PASS ' + n + (d ? ' (' + d + ')' : '')); } else { fail++; console.log('FAIL ' + n + ' ' + (d || '')); } }

const list = [
  clip('#1 北京相声大赛 site_a 2026-12-06 a.mp4', '1'),
  clip('#2 没文件的 site_b 2026-12-07 b.mp4', '0'),
  clip('#3 北京相声第二场 site_a 2026-12-08 c.mp4', '0')
];

let c = W.libCounts(list, '');
ok('空关键词 = 全量分布', c[0] === 3 && c[1] === 1 && c[2] === 2, c.join('/'));

c = W.libCounts(list, '北京');
ok('关键词收窄统计', c[0] === 2 && c[1] === 1 && c[2] === 1, c.join('/'));

c = W.libCounts(list, '  北京  ');
ok('关键词自动去空白', c[0] === 2, c.join('/'));

c = W.libCounts(list, '北京相声大赛');
ok('标题精确命中一条', c[0] === 1 && c[1] === 1, c.join('/'));

c = W.libCounts(list, '#2');
ok('按 #编号 命中', c[0] === 1 && c[2] === 1, c.join('/'));

c = W.libCounts(list, 'zzz');
ok('无命中全 0', c[0] === 0 && c[1] === 0 && c[2] === 0, c.join('/'));

W.libQuery = '北京';
c = W.libCounts(list, null);
ok('不传关键词时用 libQuery', c[0] === 2, c.join('/'));
W.libQuery = '';

// 计数口径必须与「文本命中 ∩ 状态筛选」一致
// （libFilterOk 只判下载状态，文本过滤在 apply() 里做，两者叠加才是真正显示出来的集合）
const q = '北京';
const cnt = W.libCounts(list, q);
const textHit = function (e) { return e.getAttribute('data-search').toLowerCase().indexOf(q) >= 0; };
const dlN = list.filter(function (e) { return textHit(e) && e.getAttribute('data-dl') === '1'; }).length;
const nodlN = list.filter(function (e) { return textHit(e) && e.getAttribute('data-dl') === '0'; }).length;
W.libFilter = 'dl';
const dlOnly = list.filter(function (e) { return W.libFilterOk(e); }).length;
W.libFilter = 'nodl';
const nodlOnly = list.filter(function (e) { return W.libFilterOk(e); }).length;
W.libFilter = 'all';
ok('计数 = 文本命中∩状态筛选', dlN === cnt[1] && nodlN === cnt[2], 'dl=' + dlN + '/' + cnt[1] + ' nodl=' + nodlN + '/' + cnt[2]);
ok('状态筛选独立判定不受文本影响', dlOnly === 1 && nodlOnly === 2, 'dl=' + dlOnly + ' nodl=' + nodlOnly);

// apply() 里给下拉写计数的那段必须存在
ok('apply() 写入下拉计数', html.indexOf("sel.options[0].text='全部状态 ('") > 0, '');

console.log('---');
console.log('LibCountTest: ' + pass + ' passed / ' + fail + ' failed');
if (fail > 0) process.exit(1);
