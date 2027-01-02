/**
 * build 150 回归：收藏页排序栏与管理页对齐（按收藏时间 / 按日期 / 按名称 / 按大小）。
 * build 152 追加：F3（投屏时间上屏）、F9（按标题排）、F12（排序请求快照）。
 * build 156 追加：F12-R（请求序号守卫，旧响应后到不再覆盖新排序）。
 *
 * 覆盖：
 *   1) favorites.html 排序栏 4 项的顺序、data-s 键、默认方向箭头；
 *   2) 默认方向对象 favDesc（favdate/date/size 倒序、name 升序）与服务端默认方向一致；
 *   3) 服务端 favoritesJson 支持 date(record_date 倒序) 与 size(体积倒序)，默认仍 favdate 倒序；
 *   4) build 152：name 排序键改为标题、卡片同时渲染 record_date 与 fav_date、排序请求带快照。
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
// build 152 (F12): 服务端默认方向判断改用请求发出时的快照（reqSort/reqDesc）
ok('srvDesc 把 favdate/date/size 当倒序（build 152 起读请求快照 reqSort）',
  /reqSort==='favdate'\|\|reqSort==='date'\|\|reqSort==='size'/.test(fav));
ok('build 152 (F12): 响应处理不再直接读当前 favSortBy/favDesc',
  !/var srvDesc=\(favSortBy/.test(fav) && !/if\(favDesc\[favSortBy\]/.test(fav));
ok('build 152 (F12): 请求前快照 reqSort/reqDesc（build 156 起同行尾随 mySeq 序号，build 170 起含 myEpoch 快照）',
  /var reqSort=favSortBy,reqDesc=favDesc\[reqSort\],mySeq=\+\+favSeq,myEpoch=favEpoch;/.test(fav)
  && /pageFetch\('\/api\/favorites\?sort='\+reqSort\)/.test(fav));
ok('点击同一项再切正/倒序的分支仍在', /if\(s===favSortBy\)favDesc\[s\]=!favDesc\[s\]/.test(fav));
// build 156 (F12-R): 请求序号守卫——旧排序请求的响应后到时不得覆盖新排序结果
ok('build 156 (F12-R): favSeq 计数器有初始声明', /favRetryTimer=null,favSeq=0/.test(fav));
ok('build 156 (F12-R): loadFav 发请求时取 mySeq=++favSeq（build 170 同步 myEpoch=favEpoch）',
  /reqDesc=favDesc\[reqSort\],mySeq=\+\+favSeq,myEpoch=favEpoch;/.test(fav));
ok('build 156 (F12-R): 响应回来时序号/epoch 过期即丢弃（与路径检查同一闸）',
  /if\(myEpoch!==window\.__curPageEpoch\|\|mySeq!==favSeq\|\|location\.pathname!=='\/favorites'\)return;/.test(fav));

// 3) 服务端排序
ok('favoritesJson 支持 date 排序（record_date 倒序）',
  /"date"\.equals\(s\)\)\s*\{\s*return b\.rec\.optString\("record_date", ""\)\.compareTo\(a\.rec\.optString\("record_date", ""\)\);/.test(ws));
ok('favoritesJson 支持 size 排序（体积倒序）', /"size"\.equals\(s\)\) return Long\.compare\(b\.size, a\.size\);/.test(ws));
ok('favoritesJson 默认仍 fav_date 倒序', /b\.rec\.optString\("fav_date", ""\)\.compareTo\(a\.rec\.optString\("fav_date", ""\)\)/.test(ws));

// 4) build 152：F9 按标题排 + F3 投屏时间上屏
ok('F9: name 排序改按 title（空标题回退落盘文件名）',
  /"name"\.equals\(s\)\) \{\s*String ta = a\.rec\.optString\("title", ""\);/.test(ws)
  && /if \(ta\.isEmpty\(\)\) ta = a\.fn;/.test(ws)
  && /return ta\.compareToIgnoreCase\(tb\);/.test(ws));
ok('F9: name 分支不再按落盘文件名排', !/if \("name"\.equals\(s\)\) return a\.fn\.compareToIgnoreCase\(b\.fn\);/.test(ws));
ok('F3: 卡片同时渲染 record_date 与 fav_date',
  /rdate=esc\(x\.record_date\|\|''\)/.test(fav)
  && /\(rdate\?\('投屏 '\+rdate\+' · '\):''\)\+'收藏 '\+date/.test(fav));

console.log('---');
console.log('FavSortTest: ' + pass + ' passed / ' + fail + ' failed');
if (fail > 0) process.exit(1);
