/**
 * build 165 / v2.8 发版回归（v37 批次 E：构建脚本统一闭环 v35 N-1 + 版本号 2.8 / 27）：
 *   - 工作区 4 个构建脚本（build_all.sh / apk_project/build.sh / mobile_apk_project/build.sh /
 *     apk_project/_mobile_gate.sh）TMPDIR 化：不再写死 D:/tvguo_release_stage、D:/tvguo_build、
 *     D:/mobile_build、D:/tvguo_tools（注释除外）
 *   - 产物名可由 TVGUO_TV_ARTIFACT / TVGUO_MOBILE_ARTIFACT 覆盖：工作区默认 投屏列表.apk / 手机版.apk，
 *     发布仓默认 tvguo-castlist-tv.apk / tvguo-castlist-mobile.apk
 *   - 工作区与发布仓同名脚本「除产物名默认值外」逐字一致（唯一实现，不再漂移）
 *   - 双清单（工作区 + 发布仓，TV + 手机）= 当前发版版本号（v2.9 起为 versionCode 28 / versionName 2.9）；BUILD_NO = 170
 *
 * 运行：node tests/P165ReleaseScriptTest.js（工作区与发布仓干净目录均可跑）
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const isWs = fs.existsSync(path.join(root, 'github_release/tvguo-castlist/build_all.sh'));
const repoRoot = isWs ? path.join(root, 'github_release/tvguo-castlist') : root;
function rd(p) { return fs.readFileSync(p, 'utf8'); }
const ws = rd(path.join(root, 'apk_project/src/com/tvguo/castlist/WebServer.java'));

let pass = 0, fail = 0;
function ok(n, c, d) {
  if (c) { pass++; console.log('PASS ' + n + (d ? ' (' + d + ')' : '')); }
  else { fail++; console.log('FAIL ' + n + ' ' + (d || '')); }
}
function codeLines(s) {
  return s.split('\n').filter(l => !/^\s*#/.test(l)).join('\n');
}
// 把两边的产物名默认值都归一成占位符，便于逐字比较其余内容
function norm(s) {
  return s.replace(/投屏列表\.apk/g, '<TV>').replace(/手机版\.apk/g, '<MOB>')
    .replace(/tvguo-castlist-tv\.apk/g, '<TV>').replace(/tvguo-castlist-mobile\.apk/g, '<MOB>')
    .replace(/tvguo_mobile_probe_\$\$/g, '<PROBE>');
}

const scripts = ['apk_project/build.sh', 'mobile_apk_project/build.sh', 'apk_project/_mobile_gate.sh', 'build_all.sh'];
ok('BUILD_NO = 170', /private static final String BUILD_NO = "170";/.test(ws));

// ---- 1) 工作区脚本无 D:/ 目录硬编码 ----
for (const rel of scripts) {
  const p = path.join(root, rel);
  ok('脚本存在: ' + rel, fs.existsSync(p));
  if (!fs.existsSync(p)) continue;
  const code = codeLines(rd(p));
  ok('无 D:/ 硬编码（非注释行）: ' + rel,
    !/D:\/(tvguo_release_stage|tvguo_build|mobile_build|tvguo_tools)/.test(code),
    (code.match(/D:\/[A-Za-z_]+/g) || []).slice(0, 3).join(','));
  ok('TMPDIR 化（${TMPDIR:-/tmp}）: ' + rel, /\$\{TMPDIR:-\/tmp\}/.test(rd(p)));
}

// ---- 2) 产物名环境变量覆盖 + 两边默认值 ----
const baRoot = rd(path.join(root, 'build_all.sh'));
const baRepo = rd(path.join(repoRoot, 'build_all.sh'));
ok('build_all: 产物名变量 + export（子脚本/内嵌 Python 共用）',
  /TV_ART="\$\{TVGUO_TV_ARTIFACT:-/.test(baRoot)
  && /MOB_ART="\$\{TVGUO_MOBILE_ARTIFACT:-/.test(baRoot)
  && /export TVGUO_TV_ARTIFACT="\$TV_ART" TVGUO_MOBILE_ARTIFACT="\$MOB_ART"/.test(baRoot)
  && /export TV_ART MOB_ART/.test(baRoot));
ok('build_all: 内嵌 Python 用 os.environ[TV_ART/MOB_ART]（无硬编码产物名）',
  /os\.environ\['TV_ART'\]/.test(baRoot) && /os\.environ\['MOB_ART'\]/.test(baRoot)
  && !/\['tvguo-castlist-tv\.apk', 'tvguo-castlist-mobile\.apk'\]/.test(baRoot)
  && !/\['投屏列表\.apk', '手机版\.apk'\]/.test(baRoot));
ok('gate: 手机包产物名可覆盖', /\$\{TVGUO_MOBILE_ARTIFACT:-/.test(rd(path.join(root, 'apk_project/_mobile_gate.sh'))));
ok('TV build.sh: 产物名可覆盖', /\$\{TVGUO_TV_ARTIFACT:-/.test(rd(path.join(root, 'apk_project/build.sh'))));
ok('手机 build.sh: 产物名可覆盖', /\$\{TVGUO_MOBILE_ARTIFACT:-/.test(rd(path.join(root, 'mobile_apk_project/build.sh'))));
if (isWs) {
  ok('工作区默认产物名 = 投屏列表.apk / 手机版.apk',
    /TV_ART="\$\{TVGUO_TV_ARTIFACT:-投屏列表\.apk\}"/.test(baRoot)
    && /MOB_ART="\$\{TVGUO_MOBILE_ARTIFACT:-手机版\.apk\}"/.test(baRoot)
    && /\$\{TVGUO_TV_ARTIFACT:-投屏列表\.apk\}/.test(rd(path.join(root, 'apk_project/build.sh')))
    && /\$\{TVGUO_MOBILE_ARTIFACT:-手机版\.apk\}/.test(rd(path.join(root, 'mobile_apk_project/build.sh'))));
  ok('发布仓默认产物名 = tvguo-castlist-tv.apk / tvguo-castlist-mobile.apk',
    /TV_ART="\$\{TVGUO_TV_ARTIFACT:-tvguo-castlist-tv\.apk\}"/.test(baRepo)
    && /MOB_ART="\$\{TVGUO_MOBILE_ARTIFACT:-tvguo-castlist-mobile\.apk\}"/.test(baRepo));
  ok('build_all: 工作区还顺带校验发布副本清单（两处 manifest 路径都在循环里）',
    /github_release\/tvguo-castlist\/apk_project\/AndroidManifest\.xml/.test(baRoot));
  // ---- 3) 同名脚本归一化后逐字一致（唯一实现） ----
  for (const rel of scripts) {
    const a = norm(rd(path.join(root, rel)));
    const b = norm(rd(path.join(repoRoot, rel)));
    ok('工作区与发布仓一致（除产物名默认值）: ' + rel, a === b);
  }
}

// ---- 4) 版本号 2.9 / 28（工作区 + 发布仓；TV + 手机） ----
const manifests = [path.join(root, 'apk_project/AndroidManifest.xml'), path.join(root, 'mobile_apk_project/AndroidManifest.xml')];
if (isWs) {
  manifests.push(path.join(repoRoot, 'apk_project/AndroidManifest.xml'));
  manifests.push(path.join(repoRoot, 'mobile_apk_project/AndroidManifest.xml'));
}
for (const m of manifests) {
  const s = rd(m);
  ok('清单 28 / 2.9: ' + path.relative(root, m).replace(/\\/g, '/'),
    /android:versionCode="28"/.test(s) && /android:versionName="2\.9"/.test(s));
}

// ---- 5) 无 alert( / D:/ 硬编码（gate 探测副本走 TMPDIR） ----
ok('gate 探测副本路径用 cygpath + TMPDIR/-/tmp（无 D: 硬编码）',
  !/probe="D:\//.test(rd(path.join(root, 'apk_project/_mobile_gate.sh')))
  && /tvguo_mobile_probe_\$\$\.apk/.test(rd(path.join(root, 'apk_project/_mobile_gate.sh'))));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
