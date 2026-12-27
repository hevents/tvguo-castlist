/**
 * build 136 回归：播放列表分页导航（到首页 / 上一页 / 下一页 / 到尾页）的翻页逻辑。
 *
 * 被测对象 = apk_project/assets/ui/index.html 里的 window.libNav()（页首分页条与
 * 列表末尾导航行共用）。用 Node 直接抽出该函数求值，验证：
 *   1) 四种跳转的目标页正确（首/尾/上/下）；
 *   2) 边界不越界（第 1 页再上一页、末页再下一页、单页流都停在合法页）；
 *   3) 只有真正换页时才调用 apply()（避免同页反复重绘列表）；
 *   4) scrollTop=true（列表末尾那排按钮）会滚回分页条，false（页首那排）不滚。
 *
 * 运行（不需要 Android SDK / 浏览器）：
 *   node tests/LibNavTest.js
 *   node tests/LibNavTest.js path/to/index.html
 */
const fs=require('fs');
const path=require('path');
const target=process.argv[2]||path.join(__dirname,'..','apk_project','assets','ui','index.html');
const html=fs.readFileSync(target,'utf8');
const m=html.match(/window\.libNav=function\(kind,scrollTop\)\{[\s\S]*?\n\};/);
if(!m){console.log('FAIL 未找到 libNav 定义（'+target+'）');process.exit(1);}
global.window={};
let scrolls=0;
global.document={getElementById:function(){return{scrollIntoView:function(){scrolls++;}};}};
eval(m[0]);
const W=global.window;
let applied=0;
W.libApply=function(){applied++;};
let pass=0,fail=0;
function ok(n,c,d){if(c){pass++;console.log('PASS '+n+(d?' ('+d+')':''));}else{fail++;console.log('FAIL '+n+' '+(d||''));}}
function setup(p,pg){W.libPage=p;W.libPages=pg;applied=0;}
setup(3,6);W.libNav('first',false);ok('到首页 → 1',W.libPage===1,'page='+W.libPage);
setup(3,6);W.libNav('last',false);ok('到尾页 → 末页',W.libPage===6,'page='+W.libPage);
setup(3,6);W.libNav('next',false);ok('下一页',W.libPage===4,'page='+W.libPage);
setup(3,6);W.libNav('prev',false);ok('上一页',W.libPage===2,'page='+W.libPage);
setup(1,6);W.libNav('prev',false);ok('首页再上一页不越界',W.libPage===1,'page='+W.libPage);
setup(6,6);W.libNav('next',false);ok('尾页再下一页不越界',W.libPage===6,'page='+W.libPage);
setup(1,1);W.libNav('last',false);W.libNav('next',false);ok('单页时保持 1',W.libPage===1,'page='+W.libPage);
setup(3,6);W.libNav('next',false);ok('翻页触发 apply',applied===1,'applied='+applied);
setup(1,6);W.libNav('first',false);W.libNav('prev',false);ok('已在首页时跳首页/上一页都不重绘',applied===0,'applied='+applied);
setup(3,6);scrolls=0;W.libNav('last',true);ok('scrollTop=true 触发滚动',scrolls===1,'scrolls='+scrolls);
setup(3,6);scrolls=0;W.libNav('next',false);ok('scrollTop=false 不滚动',scrolls===0,'scrolls='+scrolls);
console.log('---');
console.log('LibNavTest: '+pass+' passed / '+fail+' failed');
if(fail>0)process.exit(1);
