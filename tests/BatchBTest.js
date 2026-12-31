/**
 * build 153 回归：v34 独立复审批次 B（只改手机端 + 升 TV 构建号）。
 *
 * 覆盖：
 *   F1  (P4) 卡片四个按钮「一行等宽（各占 1/4）」实际未生效 —— 容器 btns 宽度不确定 ⇒ weight 不分配
 *   F7  (P4) 列表 / 收藏 / 搜索三处空态提示文字色不随 TV 主题变化
 *   F13 (P4) 下拉刷新触发分支未把提示条设为可见 ⇒ 「⟳ 刷新中…」看不见
 *   BUILD_NO = 153
 *
 * 运行：node tests/BatchBTest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const read = function (p) { return fs.readFileSync(path.join(root, p), 'utf8'); };
const mob = read('mobile_apk_project/src/com/tvguo/castlist/mobile/MainActivity.java');
const ws = read('apk_project/src/com/tvguo/castlist/WebServer.java');
const mman = read('mobile_apk_project/AndroidManifest.xml');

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

// ---- F1: 四个按钮一行等宽（各占 1/4）实际未生效 ----
ok('F1: btnParam 仍是 0dp + weight=1f',
  /private LinearLayout\.LayoutParams btnParam\(\) \{\s*return new LinearLayout\.LayoutParams\(0, LinearLayout\.LayoutParams\.WRAP_CONTENT, 1f\);/.test(mob));
ok('F1: 竖屏 btns 拿到确定宽度（MATCH_PARENT）',
  /item\.addView\(btns, new LinearLayout\.LayoutParams\(\s*LinearLayout\.LayoutParams\.MATCH_PARENT,/.test(mob));
ok('F1: 竖屏不再用裸 addView(btns)（= WRAP_CONTENT）', !/item\.addView\(btns\);/.test(mob));
ok('F1: 横屏 btns 拿到固定份额（0dp + weight=1f）',
  /row\.addView\(btns, new LinearLayout\.LayoutParams\(\s*0, LinearLayout\.LayoutParams\.WRAP_CONTENT, 1f\)\);/.test(mob));
ok('F1: 横屏 btns 不再是 WRAP_CONTENT（weight 才分配）',
  !/row\.addView\(btns, new LinearLayout\.LayoutParams\(\s*LinearLayout\.LayoutParams\.WRAP_CONTENT,/.test(mob));
ok('F1: 横屏 row 仍是 MATCH_PARENT（父宽度确定）',
  /item\.addView\(row, new LinearLayout\.LayoutParams\(\s*LinearLayout\.LayoutParams\.MATCH_PARENT,/.test(mob));
ok('F1: 四个按钮仍都走 btnParam()',
  (mob.match(/btns\.addView\([^)]*btnParam\(\)\)/g) || []).length === 3 && /\}\), btnParam\(\)\);/.test(mob));

// ---- F7: 空态提示文字色不随主题变化 ----
const applyTheme = block(mob, 'private void applyTheme(Theme t) {');
ok('F7: applyTheme 给 emptyList 换色', /emptyList\.setTextColor\(t\.muted\);/.test(applyTheme));
ok('F7: applyTheme 给 emptyFav 换色', /emptyFav\.setTextColor\(t\.muted\);/.test(applyTheme));
ok('F7: applyTheme 给 searchEmpty 换色', /searchEmpty\.setTextColor\(t\.muted\);/.test(applyTheme));
ok('F7: 三处换色都在 null 保护内',
  /if \(emptyList != null\) emptyList\.setTextColor\(t\.muted\);/.test(applyTheme) &&
  /if \(emptyFav != null\) emptyFav\.setTextColor\(t\.muted\);/.test(applyTheme) &&
  /if \(searchEmpty != null\) searchEmpty\.setTextColor\(t\.muted\);/.test(applyTheme));
ok('F7: mkEmpty 建 View 时仍用 theme.muted', /t\.setTextColor\(theme\.muted\);/.test(mob));
ok('F7: searchEmpty 建 View 时仍用 theme.muted', /searchEmpty\.setTextColor\(theme\.muted\);/.test(mob));

// ---- F13: 下拉刷新触发分支未把提示条设为可见 ----
ok('F13: 触发分支先置可见再设「⟳ 刷新中…」',
  /pullHint\.setVisibility\(View\.VISIBLE\);\s*pullHint\.setText\("⟳ 刷新中…"\);/.test(mob));
ok('F13: 提示条建 View 时仍是 GONE（默认不显示）',
  /pullHint = new TextView\(this\);[\s\S]{0,400}?pullHint\.setVisibility\(View\.GONE\);/.test(mob));
ok('F13: 未达阈值时仍隐藏提示条',
  /else \{\s*pullHint\.setVisibility\(View\.GONE\);\s*\}/.test(mob));

// ---- 既有约束护栏（不得被本轮改动破坏） ----
ok('约束: 手机端仍不复用 convertView（每次新建 item）',
  /public View getView\(int position, View convertView, ViewGroup parent\) \{\s*LinearLayout item = new LinearLayout\(MainActivity\.this\);/.test(mob));
ok('约束: 未引入 RecyclerView / androidx', !/androidx|RecyclerView/.test(mob));
ok('约束: 版本号已随 v2.7 发版升为 26 / 2.7（手机清单）',
  /android:versionCode="26"/.test(mman) && /android:versionName="2[.]7"/.test(mman));

// ---- BUILD_NO ----
ok('BUILD_NO = 162', /private static final String BUILD_NO = "162";/.test(ws));
ok('BUILD_TAG 仍由 BUILD_NO 派生', /private static final String BUILD_TAG = "build " \+ BUILD_NO;/.test(ws));

console.log('---');
console.log('BatchBTest: ' + pass + ' passed / ' + fail + ' failed');
if (fail > 0) process.exit(1);