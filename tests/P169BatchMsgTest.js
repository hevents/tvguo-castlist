/**
 * build 169 回归（v38 批次 D，131 §1.10 Y03）：
 * 批删保存失败的前端提示 —— 不再用「已删除 0 个文件」盖掉真实原因。
 *
 * 覆盖：
 *   1) 后端 performBatchCascadeDelete 输出 recordCommitted（只增不改，保留 ok/deletedFiles/failedFiles/deletedRecords/msg）；
 *   2) manage.html 批删循环累计 recFail/lastMsg（recordCommitted===false 及兜底条件）；
 *   3) 结束汇总分支：全失败显示 lastMsg（或默认「记录删除失败，文件已保留，请重试」）；
 *      混合成功显示「N 批记录未删除（文件已保留）」并保留失败数；无记录失败路径文案不变；
 *   4) 单文件 mgrDel 仍展示 j.msg；409 路径文案不变。
 *
 * 运行：node tests/P169BatchMsgTest.js
 */
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
function rd(p) { return fs.readFileSync(path.join(root, p), 'utf8'); }
const ws = rd('apk_project/src/com/tvguo/castlist/WebServer.java');
const mgr = rd('apk_project/assets/ui/manage.html');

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

ok('BUILD_NO = 169', /private static final String BUILD_NO = "170";/.test(ws));

// ---- 1) 后端响应字段 ----
const batch = between(ws, 'private JSONObject performBatchCascadeDelete(List<String> names, List<String> ids)', 'private void requireNonEmpty(');
ok('performBatchCascadeDelete 输出 recordCommitted', /out\.put\("recordCommitted", recordCommitted\);/.test(batch));
ok('保留 ok / deletedFiles / failedFiles / deletedRecords / msg 语义',
  /out\.put\("ok", recordCommitted && fileFail == 0\);/.test(batch)
  && /out\.put\("deletedFiles", fileOk\);/.test(batch)
  && /out\.put\("failedFiles", fileFail\);/.test(batch)
  && /out\.put\("deletedRecords", deleted\);/.test(batch)
  && /out\.put\("msg", msg\);/.test(batch));
ok('记录未提交时文案仍为「记录删除失败，文件已保留，请重试」',
  /!recordCommitted \? "记录删除失败，文件已保留，请重试"/.test(batch));

// ---- 2) 前端累计 ----
const delSel = between(mgr, 'function mgrDelSel(){', 'function mgrDel(a){');
ok('批删状态新增 recFail / lastMsg', /var done=0,fail=0,recs2=0,j=0,recFail=0,lastMsg='';/.test(delSel));
ok('响应识别 recordCommitted===false（含兜底条件）→ recFail++ 并记 lastMsg',
  /if\(x\.recordCommitted===false\|\|\(!x\.ok&&\(x\.deletedRecords\|\|0\)===0&&\(x\.deletedFiles\|\|0\)===0&&\(x\.failedFiles\|\|0\)>0&&x\.msg\)\)\{recFail\+\+;lastMsg=x\.msg\|\|lastMsg;\}/.test(delSel));
ok('结束汇总：recFail>0 且 done===0 显示 lastMsg/默认原因（err）',
  /if\(recFail>0&&done===0\)\{lt=lastMsg\|\|'记录删除失败，文件已保留，请重试';ls='err';\}/.test(delSel));
ok('结束汇总：混合成功显示「N 批记录未删除（文件已保留）」并保留失败数',
  /else if\(recFail>0\)\{lt='已删除 '\+done\+' 个文件'\+\(recs2\?\('、'\+recs2\+' 条历史'\):''\)\+'，'\+recFail\+' 批记录未删除（文件已保留）'\+\(fail\?\('，失败 '\+fail\+' 个'\):''\);ls='err';\}/.test(delSel));
ok('无记录失败路径文案保持现状',
  /else\{lt='已删除 '\+done\+' 个文件'\+\(recs2\?\('、'\+recs2\+' 条历史'\):''\)\+\(fail\?\('，失败 '\+fail\+' 个'\):''\);ls=fail\?'err':'ok';\}/.test(delSel)
  && /showToast\(lt,ls\);loadMgr\(\);return;/.test(delSel));
ok('409 中断路径文案与剩余批次数不变',
  /剩余 '\+\(bs\.length-j\+1\)\+' 批因列表更新未执行，请刷新后重试/.test(delSel));

// ---- 3) 单文件删除仍展示服务端 msg ----
const delOne = between(mgr, 'function mgrDel(a){', 'function mgrFav(a){');
ok('单文件 mgrDel 仍展示 j.msg（失败原因不被覆盖）',
  /else showToast\(j\.msg\|\|'删除失败','err'\);/.test(delOne));

console.log('---- ' + (fail === 0 ? 'ALL PASS' : 'FAILED') + ' pass=' + pass + ' fail=' + fail + ' ----');
if (fail > 0) process.exit(1);
