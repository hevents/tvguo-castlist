/**
 * build 168 回归（v38 批次 C / P1-06）：转存脚本跨轮持久化映射（收藏文件映射.txt）。
 *   - 源码级：映射文件路径、TSV 转义、原子写回、Resolve-LocalName 规则、旧内存映射已移除、四处副本一致；
 *   - 实跑级：本地 Node HTTP 模拟设备，spawn Windows PowerShell 实际执行要求脚本两轮场景：
 *       仍甲 0 请求；等长乙 1 请求且 A、B 均在；不同长度乙；长前缀截断撞名；乙排甲前；
 *       -Force 覆盖；映射缺失/损坏；无主 .part 占位；映射字段转义往返。
 *   配套调整：tests/P163FavPullTest.js。
 *
 * 运行：node tests/P168FavPullMapTest.js
 */
const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');
const crypto = require('crypto');
const { spawn, spawnSync } = require('child_process');

const root = path.join(__dirname, '..');
const isWs = fs.existsSync(path.join(root, 'github_release/tvguo-castlist'));
// 工作区：根目录完整脚本 + 发布副本；发布仓（干净目录）：完整脚本在 scripts/，模板即自身
const rootScriptPath = isWs ? path.join(root, 'tvguo-favpull.ps1') : path.join(root, 'scripts/tvguo-favpull.ps1');
const tplPath = path.join(root, 'apk_project/assets/ui/tvguo-favpull.ps1');
const relFullPath = isWs ? path.join(root, 'github_release/tvguo-castlist/scripts/tvguo-favpull.ps1') : rootScriptPath;
const relTplPath = isWs ? path.join(root, 'github_release/tvguo-castlist/apk_project/assets/ui/tvguo-favpull.ps1') : tplPath;
const ws = fs.readFileSync(path.join(root, 'apk_project/src/com/tvguo/castlist/WebServer.java'), 'utf8');
const srcFullRaw = fs.readFileSync(rootScriptPath);
const srcFull = srcFullRaw.toString('utf8').replace(/^\uFEFF/, '');
const srcTpl = fs.readFileSync(tplPath, 'utf8').replace(/^\uFEFF/, '');

let pass = 0, fail = 0;
function ok(n, c, d) {
  if (c) { pass++; console.log('PASS ' + n + (d ? ' (' + d + ')' : '')); }
  else { fail++; console.log('FAIL ' + n + ' ' + (d || '')); }
}
function between(src, a, b) {
  const i = src.indexOf(a);
  if (i < 0) return '';
  const j = b ? src.indexOf(b, i + a.length) : -1;
  return j < 0 ? src.slice(i) : src.slice(i, j);
}
function md5(buf) { return crypto.createHash('md5').update(buf).digest('hex'); }
function sha(buf) { return crypto.createHash('sha256').update(buf).digest('hex'); }

// ================= 源码级（同步） =================
ok('BUILD_NO = 168', /private static final String BUILD_NO = "170";/.test(ws));
const mapFn = between(srcFull, 'function ConvertTo-MapField(', '# ================= 方案A');
ok('映射文件位于脚本根旁路 收藏文件映射.txt（UTF-8 无 BOM）',
  /\$MapPath = Join-Path \$Root "收藏文件映射\.txt"/.test(srcFull)
  && /\[IO\.File\]::WriteAllText\(\$tmpPath, \$sb\.ToString\(\), \$Utf8NoBom\)/.test(srcFull));
ok('旧进程内映射已删除（无 Get-UniqueLocalName / RemoteLocal / UsedLocal）',
  !/function Get-UniqueLocalName\(/.test(srcFull)
  && !/\$script:RemoteLocal/.test(srcFull) && !/\$script:UsedLocal/.test(srcFull));
ok('TSV 转义：% / TAB / CR / LF → %25 / %09 / %0D / %0A，且解码逆序还原',
  /function ConvertTo-MapField\(\[string\]\$s\)/.test(mapFn)
  && /function ConvertFrom-MapField\(\[string\]\$s\)/.test(mapFn)
  && /\$s\.Replace\("%", "%25"\)\.Replace\("`t", "%09"\)\.Replace\("`r", "%0D"\)\.Replace\("`n", "%0A"\)/.test(mapFn)
  && /\$s\.Replace\("%0A", "`n"\)\.Replace\("%0D", "`r"\)\.Replace\("%09", "`t"\)\.Replace\("%25", "%"\)/.test(mapFn));
ok('原子写回：同目录 .tmp + Move-Item -LiteralPath -Force（失败仅日志不抛）',
  /\$tmpPath = \$MapPath \+ "\.tmp"/.test(mapFn)
  && /Move-Item -LiteralPath \$tmpPath -Destination \$MapPath -Force -ErrorAction Stop/.test(mapFn)
  && /catch \{[\s\S]{0,200}警告：写入收藏文件映射失败/.test(mapFn));
ok('启动读取映射（Read-FavMap）+ 反向归属 LocalOwner；损坏行跳过、异常按空映射',
  /function Read-FavMap \{/.test(mapFn)
  && /\$parts = \$line\.Split\("`t"\)/.test(mapFn)
  && /\[int64\]::TryParse\(\$parts\[1\], \[ref\]\$size\)/.test(mapFn)
  && /\$script:LocalOwner\[\$local\.ToLowerInvariant\(\)\] = \$key/.test(mapFn)
  && /按空映射处理/.test(mapFn)
  && /^Read-FavMap$/m.test(srcFull));
ok('Resolve-LocalName：有映射+本地存在+长度==want+非 Force → skip',
  /function Resolve-LocalName\(\[string\]\$remote, \[string\]\$base, \[int64\]\$want\)/.test(mapFn)
  && /if \(\$len -eq \$want\) \{[\s\S]{0,240}if \(-not \$Force\) \{ return @\{ Name = \$ml; Action = "skip" \} \}/.test(mapFn));
ok('Resolve-LocalName：有映射但长度 != want → 不覆盖旧文件，另分配新名（从 (2) 起）',
  /内容已变（长度不同）：不覆盖旧文件，同 stem 分配新名/.test(mapFn)
  && /if \(\$script:FavMap\.ContainsKey\(\$key\)\)[\s\S]{0,900}Find-FreeLocalName \$sp\.Stem \$sp\.Ext 2/.test(mapFn));
ok('Resolve-LocalName：有映射但本地缺失 → 默认复用映射名；被无关占用才重分配',
  /映射名本地不存在：默认复用映射名/.test(mapFn)
  && /if \(-not \$occupied\) \{ return @\{ Name = \$ml; Action = "download" \} \}/.test(mapFn));
ok('Resolve-LocalName：无映射 → 归属不明，绝不复用/跳过磁盘同长文件，领取全新空位',
  /无映射：归属不明。即便磁盘已有同名同长文件也不跳过、不复用/.test(mapFn)
  && /\$sp = Split-LocalName \$base\s*\n\s*\$nn = Find-FreeLocalName \$sp\.Stem \$sp\.Ext 1/.test(mapFn)
  && !/if \(\$len -eq \$want\) \{ break \}/.test(srcFull));
ok('候选空位判定 = 未被 LocalOwner 占用 + <cand> 与 <cand>.part 都不存在',
  /function Test-LocalNameFree\(\[string\]\$name\)/.test(mapFn)
  && /\$script:LocalOwner\.ContainsKey\(\$name\.ToLowerInvariant\(\)\)/.test(mapFn)
  && /if \(Test-Path -LiteralPath \$p\) \{ return \$false \}/.test(mapFn)
  && /if \(Test-Path -LiteralPath \(\$p \+ "\.part"\)\) \{ return \$false \}/.test(mapFn)
  && /while \(\$n -le 999\)/.test(mapFn)
  && /\$cand = \$baseStem \+ " \(" \+ \$n \+ "\)" \+ \$ext/.test(mapFn));
ok('主循环改用 Resolve-LocalName 决定 skip/下载；成功 ok 后 Set-FavMapEntry 写回',
  /\$pick = Resolve-LocalName \$remoteName \$baseName \$want/.test(srcFull)
  && /if \(\$pick\.Action -eq "skip"\) \{[\s\S]{0,220}continue/.test(srcFull)
  && /if \(\$res -eq "ok"\) \{[\s\S]{0,160}Set-FavMapEntry \$remoteName \$want \$name/.test(srcFull)
  && !/if \(-not \$Force -and \(Test-Path -LiteralPath \$dest\)/.test(srcFull));
ok('Save-One 不再按磁盘长度自行 skip（跳过仅凭映射+长度在 Resolve-LocalName）',
  !/if \(\$len -eq \$want\) \{ return "skip" \}/.test(srcFull)
  && !/\(\$res -eq "skip"\)/.test(srcFull));
ok('Save-One 仍经 Move-Part 转正 .part（满长 / 完成 / 416 兜底）且全链 -LiteralPath',
  (between(srcFull, 'function Save-One(', '# ================= 主流程').match(/Move-Part \$part \$dest/g) || []).length >= 3
  && /function Move-Part\(\[string\]\$part, \[string\]\$dest\)/.test(srcFull)
  && /Move-Item -LiteralPath \$part -Destination \$dest -Force -ErrorAction Stop/.test(srcFull));
ok('param / 自动发现 / partial 跳过 / 日志 / 退出码口径未动',
  /\[switch\]\$Force/.test(srcFull) && /\[switch\]\$Open/.test(srcFull)
  && /if \(\$r\.partial -eq \$true\) \{/.test(srcFull)
  && /\$LogPath = Join-Path \$Root "下载记录\.log"/.test(srcFull)
  && /if \(\$fail -gt 0\) \{ exit 1 \} else \{ exit 0 \}/.test(srcFull));
ok('四处副本字节一致（根==发布 scripts；模板==发布模板；模板保留占位且无 BOM）',
  md5(srcFullRaw) === md5(fs.readFileSync(relFullPath))
  && md5(fs.readFileSync(tplPath)) === md5(fs.readFileSync(relTplPath))
  && srcFullRaw[0] === 0xEF && srcFullRaw[1] === 0xBB && srcFullRaw[2] === 0xBF
  && fs.readFileSync(tplPath)[0] !== 0xEF
  && /\$HintIp = "__IP__"/.test(srcTpl) && /\[int\]\$Port = __PORT__,/.test(srcTpl)
  && /\$MapPath = Join-Path \$Root "收藏文件映射\.txt"/.test(srcTpl));

// ================= 实跑级（异步 + HTTP 模拟 + PowerShell） =================
function makeEnv() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'p168-'));
  const script = path.join(dir, 'tvguo-favpull.ps1');
  fs.copyFileSync(rootScriptPath, script);
  const dl = path.join(dir, 'dl');
  fs.mkdirSync(dl, { recursive: true });
  const state = { favs: [], files: {}, dav: [] };
  const server = http.createServer((req, res) => {
    const u = new URL(req.url, 'http://127.0.0.1');
    if (u.pathname === '/api/list') {
      const body = Buffer.from('{"records":[]}', 'utf8');
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', 'Content-Length': body.length });
      res.end(body);
      return;
    }
    if (u.pathname === '/api/favorites') {
      const arr = state.favs.map(f => ({
        file: f.remote,
        title: f.remote.replace(/\.mp4$/i, ''),
        size: f.buf.length,
        downloaded: true,
        partial: false
      }));
      const body = Buffer.from(JSON.stringify(arr), 'utf8');
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', 'Content-Length': body.length });
      res.end(body);
      return;
    }
    if (u.pathname.startsWith('/dav/')) {
      let remote = '';
      try { remote = decodeURIComponent(u.pathname.slice('/dav/'.length)); } catch (e) { remote = u.pathname.slice('/dav/'.length); }
      state.dav.push({ method: req.method, remote: remote });
      const buf = state.files[remote];
      if (!buf) { res.writeHead(404); res.end(); return; }
      const range = req.headers['range'];
      if (range && /^bytes=(\d+)-/.test(range)) {
        const start = parseInt(RegExp.$1, 10);
        if (start >= 0 && start < buf.length) {
          const part = buf.slice(start);
          res.writeHead(206, {
            'Content-Length': part.length,
            'Content-Range': 'bytes ' + start + '-' + (buf.length - 1) + '/' + buf.length
          });
          res.end(req.method === 'HEAD' ? undefined : part);
          return;
        }
        res.writeHead(416); res.end(); return;
      }
      res.writeHead(200, { 'Content-Length': buf.length });
      res.end(req.method === 'HEAD' ? undefined : buf);
      return;
    }
    res.writeHead(404); res.end();
  });
  return new Promise((resolve, reject) => {
    server.listen(0, '127.0.0.1', () => {
      resolve({
        dir, script, dl, state, server, port: server.address().port,
        setFavs(list) {
          state.favs = list;
          state.files = {};
          for (const f of list) state.files[f.remote] = f.buf;
        },
        davGets() { return state.dav.filter(x => x.method === 'GET').length; },
        mapPath: path.join(dir, '收藏文件映射.txt'),
        run(extra) {
          const args = ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', script,
            '-Ip', '127.0.0.1', '-Port', String(this.port), '-Dir', dl].concat(extra || []);
          return new Promise(resolve => {
            const child = spawn('powershell.exe', args, { windowsHide: true });
            let stdout = '', stderr = '';
            const timer = setTimeout(() => { try { child.kill(); } catch (e) {} }, 60000);
            child.stdout.on('data', d => { stdout += d.toString('utf8'); });
            child.stderr.on('data', d => { stderr += d.toString('utf8'); });
            child.on('error', err => { clearTimeout(timer); resolve({ status: -1, signal: null, stdout, stderr: String(err) }); });
            child.on('close', (code, signal) => { clearTimeout(timer); resolve({ status: code, signal, stdout, stderr }); });
          });
        },
        readMap() { try { return fs.readFileSync(this.mapPath, 'utf8'); } catch (e) { return null; } },
        read(name) { try { return fs.readFileSync(path.join(dl, name)); } catch (e) { return null; } },
        cleanup() {
          try { server.close(); } catch (e) {}
          try { if (server.closeAllConnections) server.closeAllConnections(); } catch (e) {}
          try { fs.rmSync(dir, { recursive: true, force: true }); } catch (e) {}
        }
      });
    });
    server.on('error', reject);
  });
}

function fill(n, seed) {
  const b = Buffer.alloc(n);
  for (let i = 0; i < n; i++) b[i] = (seed + i * 31) & 0xff;
  return b;
}

(async () => {
  const envs = [];
  const getEnv = async () => { const e = await makeEnv(); envs.push(e); return e; };
  try {
    // ---- 场景 1：两轮同名同长 —— 第 1 轮 1 请求，第 2 轮 0 请求 ----
    {
      const e = await getEnv();
      const A = Buffer.from('A'.repeat(128));
      e.setFavs([{ remote: '甲.mp4', buf: A }]);
      const r1 = await e.run();
      ok('两轮仍甲：第 1 轮下载成功（1 请求）',
        r1.status === 0 && e.davGets() === 1 && sha(e.read('甲.mp4') || Buffer.alloc(0)) === sha(A),
        'status=' + r1.status + ' gets=' + e.davGets());
      const map1 = e.readMap();
      ok('收藏文件映射.txt 写入（UTF-8 无 BOM，TSV 远端/字节/本地）',
        map1 !== null && map1 === '甲.mp4\t128\t甲.mp4\n'
        && !(fs.readFileSync(e.mapPath)[0] === 0xEF),
        'map=' + JSON.stringify(map1));
      const before = e.davGets();
      const r2 = await e.run();
      ok('两轮仍甲：第 2 轮 0 请求、A 不变（真跳过）',
        r2.status === 0 && (e.davGets() - before) === 0
        && sha(e.read('甲.mp4') || Buffer.alloc(0)) === sha(A),
        'status=' + r2.status + ' newGets=' + (e.davGets() - before));
      ok('映射原子写回后无 .tmp 残留',
        !fs.existsSync(e.mapPath + '.tmp'));
    }

    // ---- 场景 2：改为等长乙 —— 1 请求，A、B 都在（B 为乙） ----
    {
      const e = await getEnv();
      const A = Buffer.from('A'.repeat(128));
      const B = Buffer.from('B'.repeat(128));
      e.setFavs([{ remote: '甲.mp4', buf: A }]);
      const r1 = await e.run();
      e.setFavs([{ remote: '乙.mp4', buf: B }]);
      const before = e.davGets();
      const r2 = await e.run();
      const a = e.read('甲.mp4'), b = e.read('乙.mp4');
      ok('等长乙：第 2 轮 1 请求，A 保留且 B 另存为乙.mp4',
        r1.status === 0 && r2.status === 0 && (e.davGets() - before) === 1
        && a && sha(a) === sha(A) && b && sha(b) === sha(B),
        'newGets=' + (e.davGets() - before) + ' a=' + !!a + ' b=' + !!b);
      const map = e.readMap() || '';
      ok('等长乙：映射同时记录甲/乙（两条，本地名不同）',
        map.includes('甲.mp4\t128\t甲.mp4\n') && map.includes('乙.mp4\t128\t乙.mp4\n'),
        JSON.stringify(map));
    }

    // ---- 场景 3：76 汉字前缀撞名 —— 甲/乙截断后同名同长 ----
    {
      const pre = '长'.repeat(76);
      const nameA = pre + '甲.mp4';
      const nameB = pre + '乙.mp4';
      const trunc = pre + '.mp4';
      const A = fill(128, 1), B = fill(128, 2);
      const e = await getEnv();
      e.setFavs([{ remote: nameA, buf: A }]);
      const r1 = await e.run();
      const gotA = e.read(trunc);
      e.setFavs([{ remote: nameB, buf: B }]);
      const before = e.davGets();
      const r2 = await e.run();
      const gotB = e.read(pre + ' (2).mp4');
      ok('长前缀截断撞名 + 等长乙：第 1 轮落截断名，第 2 轮乙 1 请求另存 (2)',
        r1.status === 0 && r2.status === 0 && (e.davGets() - before) === 1
        && gotA && sha(gotA) === sha(A) && gotB && sha(gotB) === sha(B),
        'status=' + r1.status + '/' + r2.status + ' newGets=' + (e.davGets() - before) + ' gotA=' + !!gotA + ' gotB=' + !!gotB);
    }

    // ---- 场景 4：乙排在甲前（等长，长前缀撞名）—— 1 请求，不漏乙、不重复甲 ----
    {
      const pre = '长'.repeat(76);
      const nameA = pre + '甲.mp4';
      const nameB = pre + '乙.mp4';
      const A = fill(128, 3), B = fill(128, 4);
      const e = await getEnv();
      e.setFavs([{ remote: nameA, buf: A }]);
      await e.run();
      e.setFavs([{ remote: nameB, buf: B }, { remote: nameA, buf: A }]);
      const before = e.davGets();
      const r2 = await e.run();
      const gotA = e.read(pre + '.mp4');
      const gotB = e.read(pre + ' (2).mp4');
      ok('乙排甲前：1 请求，甲/乙内容各归其位（不出现 A、A）',
        r2.status === 0 && (e.davGets() - before) === 1
        && gotA && sha(gotA) === sha(A) && gotB && sha(gotB) === sha(B),
        'newGets=' + (e.davGets() - before) + ' a=' + (gotA && sha(gotA) === sha(A)) + ' b=' + (gotB && sha(gotB) === sha(B)));
    }

    // ---- 场景 5：同一远端内容变长 —— 不覆盖旧文件，分配 (2) 并改映射指向新名 ----
    {
      const e = await getEnv();
      const A1 = fill(128, 5), A2 = fill(200, 6);
      e.setFavs([{ remote: '甲.mp4', buf: A1 }]);
      await e.run();
      e.setFavs([{ remote: '甲.mp4', buf: A2 }]);
      const before = e.davGets();
      const r2 = await e.run();
      const oldF = e.read('甲.mp4'), newF = e.read('甲 (2).mp4');
      const map = e.readMap() || '';
      ok('远端内容变长：1 请求，旧文件保留、新内容存 甲 (2).mp4',
        r2.status === 0 && (e.davGets() - before) === 1
        && oldF && sha(oldF) === sha(A1) && newF && sha(newF) === sha(A2),
        'newGets=' + (e.davGets() - before));
      ok('内容变化后映射更新指向新本地名（旧文件不覆盖）',
        map.includes('甲.mp4\t200\t甲 (2).mp4\n') && !map.includes('甲.mp4\t128\t甲.mp4\n'),
        JSON.stringify(map));
    }

    // ---- 场景 6：截断撞名 + 不同长度乙 ----
    {
      const pre = '中'.repeat(76);
      const A = fill(128, 7), B = fill(200, 8);
      const e = await getEnv();
      e.setFavs([{ remote: pre + '甲.mp4', buf: A }]);
      await e.run();
      e.setFavs([{ remote: pre + '乙.mp4', buf: B }]);
      const before = e.davGets();
      const r2 = await e.run();
      ok('截断撞名 + 不同长度乙：1 请求，A、B 都在（长度/内容正确）',
        r2.status === 0 && (e.davGets() - before) === 1
        && sha(e.read(pre + '.mp4') || Buffer.alloc(0)) === sha(A)
        && sha(e.read(pre + ' (2).mp4') || Buffer.alloc(0)) === sha(B),
        'newGets=' + (e.davGets() - before));
    }

    // ---- 场景 7：-Force 按映射名重下覆盖 ----
    {
      const e = await getEnv();
      const A1 = fill(128, 9), A2 = Buffer.from('Z'.repeat(128));
      e.setFavs([{ remote: '甲.mp4', buf: A1 }]);
      await e.run();
      e.setFavs([{ remote: '甲.mp4', buf: A2 }]);
      const before = e.davGets();
      const r2 = await e.run(['-Force']);
      const f = e.read('甲.mp4');
      ok('-Force：1 请求，按映射名覆盖重下（本地名不变，内容更新）',
        r2.status === 0 && (e.davGets() - before) === 1
        && f && sha(f) === sha(A2) && !fs.existsSync(path.join(e.dl, '甲 (2).mp4')),
        'newGets=' + (e.davGets() - before) + ' status=' + r2.status);
    }

    // ---- 场景 8：映射缺失 / 损坏 ----
    {
      const e = await getEnv();
      const A = fill(128, 10);
      e.setFavs([{ remote: '甲.mp4', buf: A }]);
      await e.run();
      fs.rmSync(e.mapPath, { force: true });
      const before = e.davGets();
      const r2 = await e.run();
      const dup = e.read('甲 (2).mp4');
      ok('映射缺失：不凭磁盘同长跳过，1 请求另存 甲 (2).mp4（原文件保留）',
        r2.status === 0 && (e.davGets() - before) === 1
        && dup && sha(dup) === sha(A) && sha(e.read('甲.mp4') || Buffer.alloc(0)) === sha(A),
        'newGets=' + (e.davGets() - before));
      ok('映射缺失后重新写入映射指向新名',
        (e.readMap() || '').includes('甲.mp4\t128\t甲 (2).mp4\n'),
        JSON.stringify(e.readMap()));
    }
    {
      const e = await getEnv();
      const A = fill(128, 11);
      fs.writeFileSync(e.mapPath, '坏行\n甲.mp4\tnotnum\t甲.mp4\n只有两列\t1\n', 'utf8');
      e.setFavs([{ remote: '甲.mp4', buf: A }]);
      const r = await e.run();
      ok('映射损坏：跳过坏行按空映射处理，正常下载并重写干净映射（退出 0）',
        r.status === 0 && e.davGets() === 1
        && sha(e.read('甲.mp4') || Buffer.alloc(0)) === sha(A)
        && e.readMap() === '甲.mp4\t128\t甲.mp4\n',
        'status=' + r.status + ' gets=' + e.davGets() + ' map=' + JSON.stringify(e.readMap()));
    }

    // ---- 场景 9：无主 .part 占位（候选含 .part 判定，不误续接） ----
    {
      const e = await getEnv();
      const A = fill(128, 12);
      const orphan = path.join(e.dl, '甲.mp4.part');
      fs.writeFileSync(orphan, Buffer.from('orphan-part'));
      e.setFavs([{ remote: '甲.mp4', buf: A }]);
      const r = await e.run();
      ok('无主 .part 占位：跳过 甲.mp4 候选，落盘 甲 (2).mp4，孤儿 .part 原样保留',
        r.status === 0 && e.davGets() === 1
        && sha(e.read('甲 (2).mp4') || Buffer.alloc(0)) === sha(A)
        && fs.readFileSync(orphan, 'utf8') === 'orphan-part'
        && !fs.existsSync(path.join(e.dl, '甲.mp4')),
        'status=' + r.status + ' gets=' + e.davGets());
    }

    // ---- 场景 10：映射字段转义往返（TAB / CR / LF / %）+ 原子写入 ----
    {
      const e = await getEnv();
      const harness = path.join(e.dir, 'harness.ps1');
      const q = s => "'" + s.replace(/'/g, "''") + "'";
      const code = [
        "$ErrorActionPreference = 'Stop'",
        "$Dir = " + q(e.dl),
        "$MapPath = " + q(e.mapPath),
        "$LogPath = " + q(path.join(e.dir, 'log.txt')),
        "$Utf8NoBom = New-Object Text.UTF8Encoding($false)",
        "$Force = $false",
        "$src = [IO.File]::ReadAllText(" + q(e.script) + ", [Text.Encoding]::UTF8)",
        "$a = $src.IndexOf('function Log(')",
        "$b = $src.IndexOf('# ================= 方案A')",
        "Invoke-Expression $src.Substring($a, $b - $a)",
        "$orig = \"a`tb%c`r`nd\"",
        "$enc = ConvertTo-MapField $orig",
        "$dec = ConvertFrom-MapField $enc",
        "$remote = \"远`t端%1`r`n.mp4\"",
        "$local = \"本 地.mp4\"",
        "Set-FavMapEntry $remote 123 $local",
        "$raw = [IO.File]::ReadAllText($MapPath, [Text.Encoding]::UTF8)",
        "$script:FavMap = @{}; $script:LocalOwner = @{}",
        "Read-FavMap",
        "$key = $remote.ToLowerInvariant()",
        "$ent = $script:FavMap[$key]",
        "$res = @{ RoundTrip = ($dec -eq $orig); Enc = $enc; Raw = $raw; Count = $script:FavMap.Count; RemoteOk = ($ent -and $ent.Remote -eq $remote); LocalOk = ($ent -and $ent.Local -eq $local); SizeOk = ($ent -and $ent.Size -eq 123); TmpGone = (-not (Test-Path -LiteralPath ($MapPath + '.tmp'))) }",
        "$res | ConvertTo-Json -Compress"
      ].join('\n');
      fs.writeFileSync(harness, '\uFEFF' + code, 'utf8');
      const r = spawnSync('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', harness], { timeout: 30000, windowsHide: true, encoding: 'utf8' });
      let j = null;
      try {
        const lines = (r.stdout || '').trim().split(/\r?\n/);
        j = JSON.parse(lines[lines.length - 1]);
      } catch (err) {}
      ok('映射字段转义往返：TAB/CR/LF/% 编码为 %09/%0D/%0A/%25 并可原样解码',
        !!j && j.RoundTrip === true && /%09/.test(j.Enc) && /%0D/.test(j.Enc) && /%0A/.test(j.Enc) && /%25/.test(j.Enc),
        'status=' + r.status + ' enc=' + (j && j.Enc) + ' err=' + (r.stderr || '').slice(0, 120));
      ok('映射持久化可读回：含制表/换行/百分号远端名与本地名完整还原，无 .tmp 残留',
        !!j && j.Count === 1 && j.RemoteOk === true && j.LocalOk === true && j.SizeOk === true && j.TmpGone === true
        && !/\t远\t/.test(j.Raw),
        JSON.stringify(j && { Count: j.Count, RemoteOk: j.RemoteOk, LocalOk: j.LocalOk, SizeOk: j.SizeOk, TmpGone: j.TmpGone }));
    }
  } catch (err) {
    fail++;
    console.log('FAIL 实跑异常: ' + (err && err.stack ? err.stack : err));
  } finally {
    for (const e of envs) e.cleanup();
  }
  console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
  if (fail > 0) process.exit(1);
})();
