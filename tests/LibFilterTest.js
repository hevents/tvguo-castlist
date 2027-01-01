/**
 * build 137 回归：播放列表「已下载 / 未下载」筛选 + 勾选批量删除的前端逻辑。
 *
 * 被测对象 = apk_project/assets/ui/index.html 里的
 *   window.libFilterOk(el)   —— 按卡片 data-dl 属性判定是否命中当前筛选
 *   window.libPickBoxes()    —— 取当前页可见的勾选框
 *   window.libSelAll(on)     —— 全选/取消全选并维护 libPicked
 *   window.libBulkSync()     —— 同步「删除选中」按钮上的数量与显示条件
 *
 * 用 Node + 极简 DOM 桩求值（不依赖浏览器 / Android SDK）。
 * 运行：
 *   node tests/LibFilterTest.js
 */
const fs=require('fs');
const path=require('path');
const target=process.argv[2]||path.join(__dirname,'..','apk_project','assets','ui','index.html');
const html=fs.readFileSync(target,'utf8');

function extract(name){
  const re=new RegExp('window\\.'+name+'=function\\([^)]*\\)\\{[\\s\\S]*?\\n\\};');
  const m=html.match(re);
  if(!m){console.log('FAIL 未找到 '+name+' 定义（'+target+'）');process.exit(1);}
  return m[0];
}

// ---- 极简 DOM 桩 ----
function clip(dl,id,hidden){return {className:'clip',dl:dl,hidden:!!hidden,id:id};}
function box(art,id){return {className:'rpick',value:String(id),checked:false,parentNode:{className:'label',parentNode:art}};}

let boxes=[];
const delBtn={textContent:''};
const bulk={hidden:false};
global.document={
  querySelectorAll:function(sel){return sel==='#clipList .rpick'?boxes:[];},
  getElementById:function(id){if(id==='clipDelSel')return delBtn;if(id==='clipBulk')return bulk;return null;}
};
global.window={};
eval(extract('libFilterOk'));
eval(extract('libPickBoxes'));
eval(extract('libSelAll'));
eval(extract('libBulkSync'));
eval(extract('libRestorePicked'));
const W=global.window;
let pass=0,fail=0;
function ok(n,c,d){if(c){pass++;console.log('PASS '+n+(d?' ('+d+')':''));}else{fail++;console.log('FAIL '+n+' '+(d||''));}}

const cDl={className:'clip',getAttribute:function(k){return k==='data-dl'?'1':'x';}};
const cNo={className:'clip',getAttribute:function(k){return k==='data-dl'?'0':'x';}};

// ---- 1) 筛选判定 ----
W.libFilter='all';ok('全部：有文件的命中',W.libFilterOk(cDl)===true,'');
ok('全部：未下载的命中',W.libFilterOk(cNo)===true,'');
W.libFilter='dl';ok('已下载：只留有文件的',W.libFilterOk(cDl)===true&&W.libFilterOk(cNo)===false,'');
W.libFilter='nodl';ok('未下载：只留没文件的',W.libFilterOk(cNo)===true&&W.libFilterOk(cDl)===false,'');

// ---- 2) 全选只作用于「当前页可见」的勾选框 ----
const art1=clip('0',11,false), art2=clip('0',12,true);   // art2 隐藏 = 不在当前页
boxes=[box(art1,11),box(art2,12)];
W.libFilter='nodl';W.libPicked={};
W.libSelAll(true);
ok('全选只勾当前页可见项',boxes[0].checked===true&&boxes[1].checked===false,'');
ok('libPicked 只记可见项',Object.keys(W.libPicked).length===1&&W.libPicked['11']===1,JSON.stringify(W.libPicked));
W.libSelAll(false);
ok('取消全选清空 libPicked',Object.keys(W.libPicked).length===0,JSON.stringify(W.libPicked));

// ---- 3) 按钮计数与显示条件 ----
W.libFilter='nodl';W.libPicked={};
boxes=[box(clip('0',21,false))];
W.libBulkSync();
ok('未下载筛选下显示批量按钮',bulk.hidden===false,'');
ok('未勾选时按钮为默认文案',delBtn.textContent==='✕ 删除选中',delBtn.textContent);
W.libPicked['21']=1;
W.libBulkSync();
ok('勾选后按钮带数量',delBtn.textContent==='✕ 删除选中（1）',delBtn.textContent);
W.libFilter='dl';
W.libBulkSync();
ok('已下载筛选下也显示批量栏（build 142 P4-1）',bulk.hidden===false,'');
boxes=[];
W.libBulkSync();
ok('没有勾选框时隐藏批量栏',bulk.hidden===true,'');

// ---- 4) build 141: SSE 重建 #dyn 后勾选态还原（libRestorePicked） ----
const art3=clip('0',31,false), art4=clip('0',32,false);
boxes=[box(art3,31),box(art4,32)];
W.libFilter='nodl';W.libPicked={'31':1};
W.libRestorePicked();
ok('重建后勾选态按 libPicked 还原',boxes[0].checked===true&&boxes[1].checked===false,'');
ok('还原后按钮计数不虚高',delBtn.textContent==='✕ 删除选中（1）',delBtn.textContent);
W.libPicked={'31':1,'32':1};
W.libRestorePicked();
ok('多条勾选全部还原',boxes[0].checked===true&&boxes[1].checked===true,'');
// 记录已被删/已不在 DOM：id 必须剔除，否则按钮计数虚高、批删请求带幽灵 id
boxes=[box(art3,31)];
W.libPicked={'31':1,'99':1};
W.libRestorePicked();
ok('DOM 中已消失的 id 被剔除',Object.keys(W.libPicked).length===1&&W.libPicked['31']===1,JSON.stringify(W.libPicked));
ok('剔除后按钮计数同步',delBtn.textContent==='✕ 删除选中（1）',delBtn.textContent);
// 全选 → 重建：勾选与计数都要对得上
boxes=[box(art3,31),box(art4,32)];
W.libPicked={};
W.libSelAll(true);
boxes=[box(art3,31),box(art4,32)];   // SSE 重建：新的未选中勾选框
W.libRestorePicked();
ok('全选后重建仍保持全选',boxes[0].checked===true&&boxes[1].checked===true,'');
ok('全选后重建计数为 2',delBtn.textContent==='✕ 删除选中（2）',delBtn.textContent);

// ---- 5) build 142/164: 批删请求的 500 条上限（P4-2；P2-09 改为按列表当前显示顺序取前 500） ----
let capturedUrl='';
function thenable(){return {then:function(){return thenable();},catch:function(){return thenable();}};}
global.showToast=function(){};
global.pageFetch=function(url){capturedUrl=url;return thenable();};
eval(extract('libBatchIds'));
eval(extract('libDelSel'));
function sentIds(){
  const q=(capturedUrl.split('?')[1]||'').split('&')[0];
  return decodeURIComponent(q).replace(/^ids=/,'').split(',');
}
// build 164（P2-09）：提交顺序 = #clipList .rpick 的 DOM 顺序（列表当前显示顺序），不再是 id 数值序
boxes=[box(clip('0',0,false),5),box(clip('0',0,false),2),box(clip('0',0,false),8)];
W.libPicked={'5':1,'2':1,'8':1};
W.libDelSel();
let sent=sentIds();
ok('按显示顺序提交（非 id 升序）',sent.join(',')==='5,2,8',sent.join(','));
boxes=[box(clip('0',0,false),3),box(clip('0',0,false),1)];
W.libPicked={'3':1,'1':1,'99':1};
W.libDelSel();
sent=sentIds();
ok('DOM 顺序优先，DOM 中不存在的 id 兜底补末',sent.join(',')==='3,1,99',sent.join(','));
// 800 条：显示顺序 800→1（最新在前），只保留先显示的前 500
boxes=[];for(let i=800;i>=1;i--)boxes.push(box(clip('0',0,false),i));
W.libPicked={};for(let i=1;i<=800;i++)W.libPicked[String(i)]=1;
W.libDelSel();
sent=sentIds();
ok('超 500 条时只提交 500 个 id',sent.length===500,String(sent.length));
ok('截断保留列表显示顺序的前 500（显示序 800→1）',sent[0]==='800'&&sent[499]==='301','首 '+sent[0]+' 末 '+sent[499]);
W.libPicked={};
for(let i=1;i<=500;i++)W.libPicked[String(i)]=1;
W.libDelSel();
sent=sentIds();
ok('恰好 500 条不截断',sent.length===500,String(sent.length));

console.log('---');
console.log('LibFilterTest: '+pass+' passed / '+fail+' failed');
if(fail>0)process.exit(1);
