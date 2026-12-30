/**
 * build 150 回归：收藏页排序栏与管理页对齐（按收藏时间 / 按日期 / 按名称 / 按大小）。
 *
 * 覆盖：
 *   1) favorites.html 排序栏 4 项的顺序、data-s 键、默认方向箭头；
 *   2) 默认方向对象 favDesc（favdate/date/size 倒序、name 升序）与服务端默认方向一致；
 *   3) 服务端 favoritesJson 支持 date(record_date 倒序) 与 size(体积倒序)，默认仍 favdate 倒序。
 *
 * 运行：node tests/FavSortTest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const fav = fs.readFileSync(path.join(root, 'apk_project', 'assets', 'ui', 'favorites.html'), 'utf8');
const ws = fs.readFileSync(path.join(root, 'apk_project', 'src', 'com', 'tvguo', 'castlist', 'WebServer.java'), 'utf8');

let pass = 0, fail = 0;
function ok(n, c, d) {
  if (c) { pass++; console.log('PASS ' + n + (d ? ' (' + d + ')' : '')); }
  else { fail++; console.log('FAIL ' + n + ' ' + (d || '')); }
}

// 1) 排序栏：4 项，顺序 = 收藏时间 → 日期 → 名称 → 大小
const items = [];
const re = /<a[^>]*data-s="([a-z]+)"[^>]*>([^<]*?)\s*<span class="sdir">([↑↓])<\/span>/g;
let mm;
while ((mm = re.exec(fav)) !== null) items.push({ key: mm[1], label: mm[2].trim(), dir: mm[3] });
ok('排序栏 4 项', items.length === 4, 'n=' + items.length);
ok('顺序 = 按收藏时间 / 按日期 / 按名称 / 按大小',
  items.map(function (x) { return x.key; }).join(',') === 'favdate,date,name,size',
  items.map(function (x) { return x.key; }).join(','));
ok('文案与管理页一致（按日期 / 按名称 / 按大小）',
  items.length === 4 && items[0].label === '按收藏时间' && items[1].label === '按日期'
  && items[2].label === '按名称' && items[3].label === '按大小',
  items.map(function (x) { return x.label; }).join('/'));
ok('默认方向 ↓ ↓ ↑ ↓', items.map(function (x) { return x.dir; }).join('') === '↓↓↑↓',
  items.map(function (x) { return x.dir; }).join(''));
ok('默认高亮在「按收藏时间」', /class="on"[^>]*data-s="favdate"/.test(fav));

// 2) 默认方向对象 + 服务端默认方向判断
ok('favDesc 含 4 个键且默认方向正确',
  /favDesc=\{favdate:true,date:true,name:false,size:true\}/.test(fav));
ok('srvDesc 把 favdate/date/size 当倒序', /favSortBy==='favdate'\|\|favSortBy==='date'\|\|favSortBy==='size'/.test(fav));
ok('点击同一项再切正/倒序的分支仍在', /if\(s===favSortBy\)favDesc\[s\]=!favDesc\[s\]/.test(fav));

// 3) 服务端排序
ok('favoritesJson 支持 date 排序（record_date 倒序）',
  /"date"\.equals\(s\)\)\s*\{\s*return b\.rec\.optString\("record_date", ""\)\.compareTo\(a\.rec\.optString\("record_date", ""\)\);/.test(ws));
ok('favoritesJson 支持 size 排序（体积倒序）', /"size"\.equals\(s\)\) return Long\.compare\(b\.size, a\.size\);/.test(ws));
ok('favoritesJson 默认仍 fav_date 倒序', /b\.rec\.optString\("fav_date", ""\)\.compareTo\(a\.rec\.optString\("fav_date", ""\)\)/.test(ws));

console.log('---');
console.log('FavSortTest: ' + pass + ' passed / ' + fail + ' failed');
if (fail > 0) process.exit(1);
