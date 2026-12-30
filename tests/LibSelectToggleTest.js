/**
 * build 151 回归：网页播放列表「全选本页」可一键取消（UI-06）。
 *
 * 被测对象 = apk_project/assets/ui/index.html 里的
 *   window.libSelAllToggle() —— 当前可见勾选框已全选时再点=取消，否则全选
 *   window.libBulkSync()     —— 「全选本页」按钮文案随之切 ☐ 全选本页 / ☑ 取消全选本页
 * 用 Node + 极简 DOM 桩求值（不依赖浏览器 / Android SDK）。
 * 运行：node tests/LibSelectToggleTest.js
 */
const fs = require('fs');
const path = require('path');
const target = process.argv[2] || path.join(__dirname, '..', 'apk_project', 'assets', 'ui', 'index.html');
const html = fs.readFileSync(target, 'utf8');

function extract(name) {
  const re = new RegExp('window\\.' + name + '=function\\([^)]*\\)\\{[\\s\\S]*?\\n\\};');
  const m = html.match(re);
  if (!m) { console.log('FAIL 未找到 ' + name + ' 定义'); process.exit(1); }
  return m[0];
}

function clip(dl, id, hidden) { return { className: 'clip', dl: dl, hidden: !!hidden, id: id }; }
function box(art, id) { return { className: 'rpick', value: String(id), checked: false, parentNode: { className: 'label', parentNode: art } }; }

let boxes = [];
const delBtn = { textContent: '' }, selAllBtn = { textContent: '' }, bulk = { hidden: false };
global.document = {
  querySelectorAll: function (sel) { return sel === '#clipList .rpick' ? boxes : []; },
  getElementById: function (id) {
    if (id === 'clipDelSel') return delBtn;
    if (id === 'clipSelAll') return selAllBtn;
    if (id === 'clipBulk') return bulk;
    return null;
  }
};
global.window = {};
['libFilterOk', 'libPickBoxes', 'libSelAll', 'libSelAllToggle', 'libBulkSync', 'libRestorePicked'].forEach(function (n) { eval(extract(n)); });
const W = global.window;
let pass = 0, fail = 0;
function ok(n, c, d) { if (c) { pass++; console.log('PASS ' + n + (d ? ' (' + d + ')' : '')); } else { fail++; console.log('FAIL ' + n + ' ' + (d || '')); } }

const art1 = clip('0', 11, false), art2 = clip('0', 12, false);
boxes = [box(art1, 11), box(art2, 12)];
W.libFilter = 'nodl'; W.libPicked = {};
W.libBulkSync();
ok('初始文案 ☐ 全选本页', selAllBtn.textContent === '☐ 全选本页', selAllBtn.textContent);

W.libSelAllToggle();
ok('未全选 → 点一下全选', boxes[0].checked === true && boxes[1].checked === true, '');
ok('全选后文案变 ☑ 取消全选本页', selAllBtn.textContent === '☑ 取消全选本页', selAllBtn.textContent);
ok('libPicked 记两条', Object.keys(W.libPicked).length === 2, JSON.stringify(W.libPicked));

W.libSelAllToggle();
ok('已全选 → 再点取消全部', boxes[0].checked === false && boxes[1].checked === false, '');
ok('取消后文案回到 ☐ 全选本页', selAllBtn.textContent === '☐ 全选本页', selAllBtn.textContent);
ok('libPicked 清空', Object.keys(W.libPicked).length === 0, JSON.stringify(W.libPicked));

// 只勾了一条（半选）→ 点一下应该变成全选，而不是取消
boxes = [box(art1, 11), box(art2, 12)];
boxes[0].checked = true; W.libPicked = { '11': 1 };
W.libBulkSync();
ok('半选时文案仍为 ☐ 全选本页', selAllBtn.textContent === '☐ 全选本页', selAllBtn.textContent);
W.libSelAllToggle();
ok('半选 → 点一下补齐全选', boxes[0].checked === true && boxes[1].checked === true, '');

// 隐藏（不在当前页）的勾选框不参与判定
const art3 = clip('0', 13, true);
boxes = [box(art1, 11), box(art3, 13)];
boxes[0].checked = true; W.libPicked = { '11': 1 };
W.libBulkSync();
ok('不可见勾选框不算「已全选」', selAllBtn.textContent === '☑ 取消全选本页', selAllBtn.textContent);

// 没有可见勾选框时不误判为「已全选」
boxes = [];
W.libBulkSync();
ok('无勾选框时文案为 ☐ 全选本页', selAllBtn.textContent === '☐ 全选本页', selAllBtn.textContent);

console.log('---');
console.log('LibSelectToggleTest: ' + pass + ' passed / ' + fail + ' failed');
if (fail > 0) process.exit(1);
