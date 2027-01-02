/* UI-4 build 69: 公共前端逻辑（原 page() 内联 <script> 外置）。
   GET 协议函数体逐字保留；软导航、SSE、toast、确认层、生命周期契约不变。
   head 中只加载一次，软导航换 body 后由 pump() 显式调用 applyNavCurrent()。 */
(function(){
'use strict';

/* ---------- 二维码：/qr.js 已先加载；SVG 全局缓存，只生成一次 ---------- */
window.renderMobileQr=function(){
  var box=document.getElementById('mobileQr');if(!box)return;
  if(window.__mobileQrSvg){box.innerHTML=window.__mobileQrSvg;return;}
  var url=location.origin+'/mobile.apk';
  var u=document.getElementById('mobileQrUrl');if(u)u.textContent=url;
  try{
    var qr=qrcode(0,'M');qr.addData(url);qr.make();
    var n=qr.getModuleCount(),pad=4,total=n+pad*2;
    var s='<svg xmlns="http://www.w3.org/2000/svg" width="100%" height="100%"'
      +' viewBox="0 0 '+total+' '+total+'" shape-rendering="crispEdges">';
    s+='<rect width="'+total+'" height="'+total+'" fill="#fff"/>';
    for(var r=0;r<n;r++){for(var c=0;c<n;c++){if(qr.isDark(r,c)){
      s+='<rect x="'+(c+pad)+'" y="'+(r+pad)+'" width="1" height="1" fill="#000"/>';}}}
    s+='</svg>';window.__mobileQrSvg=s;box.innerHTML=s;
  }catch(e){box.textContent='二维码生成失败：'+e.message;}
};

/* ---------- 导航高亮（软导航后需重新调用） ---------- */
window.applyNavCurrent=function(cur){
  var p=cur||location.pathname,nav=document.getElementById('nav');if(!nav)return;
  var as=nav.getElementsByTagName('a');
  for(var i=0;i<as.length;i++){
    if(as[i].getAttribute('data-p')===p){as[i].className='on';as[i].setAttribute('aria-current','page');}
    else{as[i].className='';as[i].removeAttribute('aria-current');}
  }
};

/* ---------- 自定义确认层（替代原生 confirm） ---------- */
window.__confirmCleanup=null;
window.closeConfirm=function(){if(window.__confirmCleanup)window.__confirmCleanup();};
window.askConfirm=function(message){
  closeConfirm();var mask=document.getElementById('confirmMask');
  if(!mask)return Promise.resolve(false);var old=document.activeElement;
  document.getElementById('confirmTitle').textContent='确认删除';
  document.getElementById('confirmText').textContent=message;mask.hidden=false;
  var ok=document.getElementById('confirmOk'),cancel=document.getElementById('confirmCancel'),resolveFn;
  function finish(v){document.removeEventListener('keydown',key,true);mask.hidden=true;
    window.__confirmCleanup=null;if(old&&old.focus)try{old.focus();}catch(e){}if(resolveFn)resolveFn(v);}
  function key(e){if(e.key==='Escape'){e.preventDefault();e.stopPropagation();finish(false);}
    else if(e.key==='Tab'){e.preventDefault();(document.activeElement===ok?cancel:ok).focus();}
    else if(e.key==='ArrowLeft'||e.key==='ArrowRight'){e.preventDefault();
      (document.activeElement===ok?cancel:ok).focus();}}
  ok.onclick=function(){finish(true);};cancel.onclick=function(){finish(false);};
  mask.onclick=function(e){if(e.target===mask)finish(false);};
  window.__confirmCleanup=function(){finish(false);};
  document.addEventListener('keydown',key,true);cancel.focus();
  return new Promise(function(resolve){resolveFn=resolve;});
};

/* ---------- 常驻 toast（替代原生 alert） ---------- */
window.clearToasts=function(){var w=document.getElementById('toastWrap');if(w)w.innerHTML='';};
window.showToast=function(msg,type){
  var wrap=document.getElementById('toastWrap');if(!wrap)return null;
  var el=document.createElement('div');
  el.className='toast'+(type==='err'?' err':type==='ok'?' ok':'');
  el.setAttribute('role',type==='err'?'alert':'status');
  var txt=document.createElement('span');txt.textContent=String(msg==null?'':msg);
  el.appendChild(txt);
  var x=document.createElement('button');x.type='button';x.className='toast-x';
  x.setAttribute('aria-label','关闭提示');x.textContent='×';el.appendChild(x);
  wrap.appendChild(el);
  var timer=null,closed=false;
  function untag(t){if(window.__pageTimers)window.__pageTimers=window.__pageTimers.filter(function(z){return z!==t;});}
  function drop(){if(closed)return;closed=true;
    if(timer){clearTimeout(timer);untag(timer);timer=null;}
    el.classList.add('leaving');
    var t=setTimeout(function(){untag(t);if(el.parentNode)el.parentNode.removeChild(el);},260);
    if(window.__pageTimers)window.__pageTimers.push(t);}
  function arm(){timer=setTimeout(drop,type==='err'?7000:4200);
    if(window.__pageTimers)window.__pageTimers.push(timer);}
  x.onclick=drop;
  el.onmouseenter=function(){if(timer){clearTimeout(timer);untag(timer);timer=null;}};
  el.onmouseleave=function(){if(!closed&&!timer)arm();};
  arm();return el;
};

/* ---------- 软导航 + 页面生命周期（build 58~60 契约） ---------- */
if(!window.__softNavInstalled){
window.__softNavInstalled=true;
/* build 170（v38 P3-01）：跨软导航的页面身份 epoch。
   panel.js 只加载一次不被软导航重跑；每次页面脚本重执行 newPageEpoch() 取新值，
   stopOldPage() 离开即递增使旧页在途请求全部过期（与 pageFetch abort 双保险）。 */
window.__pageEpoch=0;window.__curPageEpoch=0;
window.newPageEpoch=function(){window.__curPageEpoch=++window.__pageEpoch;return window.__curPageEpoch;};
window.isPageEpoch=function(e){return e===window.__curPageEpoch;};
var routes={'/':1,'/favorites':1,'/manage':1,'/status':1},shownPath=location.pathname,busy=false,queued=null,controller=null;
window.__pageTimers=[];window.__pageControllers=[];window.__pageListeners=[];
// v4 P3-4: 可选 ownList——调用方可登记自己的 controller，停止自己的轮询时只 abort 自己那部分，
// 不再误伤同页其它在途写请求（如安装/删除）。全局 __pageControllers 仍保留，供软导航离开页面时统一清理。
window.pageFetch=function(url,ownList){
  var c=new AbortController();window.__pageControllers.push(c);
  if(ownList)ownList.push(c);
  function done(){
    var i=window.__pageControllers.indexOf(c);if(i>=0)window.__pageControllers.splice(i,1);
    if(ownList){var j=ownList.indexOf(c);if(j>=0)ownList.splice(j,1);}
  }
  return fetch(url,{credentials:'same-origin',cache:'no-store',signal:c.signal})
    .then(function(r){done();return r;},function(e){done();throw e;});
};
function stopOldPage(){
  try{window.closeConfirm();}catch(e){}
  try{if(window.clearToasts)window.clearToasts();}catch(e){}
  try{if(window.closeTheme)window.closeTheme();}catch(e){}
  try{if(window.es&&window.es.close)window.es.close();}catch(e){}
  try{if(window.mgrEs&&window.mgrEs.close)window.mgrEs.close();}catch(e){}
  try{window.__pageTimers.forEach(function(t){clearInterval(t);clearTimeout(t);});}catch(e){}
  try{window.__pageControllers.forEach(function(c){c.abort();});}catch(e){}
  try{window.__pageListeners.forEach(function(x){x.target.removeEventListener(x.type,x.fn,x.options);});}catch(e){}
  window.__pageTimers=[];window.__pageControllers=[];window.__pageListeners=[];
  /* P3-4: 软导航离开页面时必须 clearTimeout，否则 600ms 防抖定时器会在旧页销毁后触发旧页请求 */
  try{if(window.favTimer){clearTimeout(window.favTimer);window.favTimer=null;}}catch(e){}
  try{if(window.mgrTimer){clearTimeout(window.mgrTimer);window.mgrTimer=null;}}catch(e){}
  window.es=null;window.mgrEs=null;window.__dlTimer=null;
  /* build 170（v38 P3-01）：离开即作废旧页身份（旧响应即使未及 abort 落地也会被守卫丢弃） */
  window.__curPageEpoch=++window.__pageEpoch;
}
window.addEventListener('pagehide',function(e){if(!e.persisted)stopOldPage();});
function runScript(old){return new Promise(function(resolve){
  var s=document.createElement('script');
  if(old.src){s.src=old.src;s.async=false;s.onload=resolve;s.onerror=resolve;}
  else{s.textContent=old.textContent;}
  document.body.appendChild(s);if(!old.src)resolve();});}
async function pump(){
  if(busy||!queued)return;var job=queued;queued=null;busy=true;
  document.body.classList.add('softnav-busy');
  if(controller)controller.abort();controller=new AbortController();var signal=controller.signal;
  try{var r=await fetch(job.path,{credentials:'same-origin',cache:'no-cache',signal:signal});
    if(!r.ok)throw new Error('HTTP '+r.status);var html=await r.text();
    if(signal.aborted)throw new DOMException('superseded','AbortError');
    if(queued){document.body.classList.remove('softnav-busy');busy=false;controller=null;pump();return;}
    var doc=new DOMParser().parseFromString(html,'text/html');
    stopOldPage();document.body.innerHTML=doc.body.innerHTML;document.title=doc.title;
    shownPath=job.path;if(job.push)history.pushState({softnav:1},'',job.path);window.scrollTo(0,0);
    /* UI-4: head 里的公共 JS 不会重跑，导航高亮需在 URL 更新后显式刷新 */
    try{window.applyNavCurrent(job.path);}catch(e){}
    var scripts=doc.body.querySelectorAll('script');
    for(var i=0;i<scripts.length;i++)await runScript(scripts[i]);
  }catch(e){document.body.classList.remove('softnav-busy');busy=false;controller=null;
    if(e.name==='AbortError'){if(queued)pump();return;}
    location.href=job.path;return;}
  document.body.classList.remove('softnav-busy');busy=false;controller=null;
  if(queued)pump();
}
function go(path,push){if(!busy&&path===shownPath)return;
  queued={path:path,push:push};pump();}
document.addEventListener('click',function(e){
  if(e.defaultPrevented||e.button!==0||e.metaKey||e.ctrlKey||e.shiftKey||e.altKey)return;
  var a=e.target.closest?e.target.closest('a'):null;if(!a||a.target||a.hasAttribute('download'))return;
  var u=new URL(a.href,location.href);if(u.origin!==location.origin||!routes[u.pathname])return;
  e.preventDefault();go(u.pathname+u.search,true);});
window.addEventListener('popstate',function(){go(location.pathname,false);});
}

/* ---------- 通用操作（列表页 + 管理页共用；GET 协议不变） ---------- */
/* build 82: 列表页「下载 / 重试 / 重试补全」原是裸 <a href="/api/download">，
   点击整页导航到 API，浏览器直接显示 {"ok":true,"msg":"已开始下载"} JSON。
   与 tvPlay 同口径：fetch 拦截，按钮就地反馈；SSE update 随后会重建 #dyn 显示进度条。 */
window.dlStart=function(a){
  /* build 152 (F10): 与 tvPlay 同模式——j.msg 改用 textContent 赋值，不当 HTML 解析 */
  var old=a.textContent;a.textContent='⏳ 提交中…';
  fetch(a.href).then(function(r){return r.json()}).then(function(j){
    a.textContent=j.ok?'✓ 已开始下载':'✗ '+(j.msg||'失败');
    if(!j.ok)setTimeout(function(){a.textContent=old},3000);
  }).catch(function(){a.textContent='✗ 请求失败';
    setTimeout(function(){a.textContent=old},3000)});
  return false;
};
window.tvPlay=function(a){
  /* build 152 (F10): 服务端 msg 是回显的原始查询参数（未经 safeFilename 净化），
     改用 textContent 赋值——不再把它当 HTML 解析。当前无可达注入路径，属纵深防御加固。 */
  var old=a.textContent;a.textContent='⏳ 发送中…';
  fetch(a.href).then(function(r){return r.json()}).then(function(j){
    a.textContent=j.ok?'✓ 已发送到电视':'✗ '+(j.msg||'失败');
    setTimeout(function(){a.textContent=old},3000);
  }).catch(function(){a.textContent='✗ 请求失败';
    setTimeout(function(){a.textContent=old},3000)});
  return false;
};
window.delFile=function(a){
  askConfirm('删除此文件？\n文件删除后不可恢复。').then(function(yes){if(!yes)return;
    fetch(a.href).then(function(r){return r.json()}).then(function(j){
      a.innerHTML=j.ok?'✓ 已删除':'✗ 失败';
      if(j.ok&&location.pathname==='/manage'){setTimeout(function(){location.reload()},600);}
      else{setTimeout(function(){a.innerHTML='✕ 删除'},3000);}
    }).catch(function(){a.innerHTML='✗ 请求失败';
      setTimeout(function(){a.innerHTML='✕ 删除'},3000)});});
  return false;
};
window.delFull=function(a){
  // A02 安全网：先只读预览连带删除范围，确认框里明确列出将被一起删掉的同名记录。
  // HHZ.3 D2: 预览返回的 sig（目标集合签名）必须原样带回提交请求；
  // 服务端重新计算后不一致就整次拒绝，杜绝「确认框显示 1 条、实际删 2 条」。
  // 预览失败时**不再继续**——无法确认删除范围就取消，而不是盲删。
  var base='删除此视频？\n下载文件和播放历史都会删除，不可恢复。';
  var sig=null;
  fetch(a.href.replace('/api/deletefull?','/api/deletepreview?'))
    .then(function(r){return r.json()})
    .then(function(p){
      if(!p||!p.ok)throw new Error('preview failed');
      sig=p.sig||'';
      if(p.cascadeCount>1){
        var ts=(p.cascadeTitles||[]).slice(0,5).map(function(t){return '· '+t}).join('\n');
        var more=p.cascadeCount>5?('\n… 共 '+p.cascadeCount+' 条'):'';
        return askConfirm(base+'\n\n⚠️ 共有 '+p.cascadeCount+' 条同名记录指向同一文件，将被一起删除：\n'+ts+more);
      }
      return askConfirm(base);
    })
    .catch(function(){
      showToast('无法确认删除范围，已取消删除','err');
      return null;
    })
    .then(function(yes){if(!yes)return;
    var url=a.href+(sig?'&sig='+encodeURIComponent(sig):'');
    fetch(url).then(function(r){return r.json()}).then(function(j){
      if(j.code===409){showToast(j.msg||'列表已更新，请刷新后重试','err');
        setTimeout(function(){location.reload()},2500);return;}
      a.innerHTML=j.ok?'✓ 已删除':'✗ 失败';
      if(j.ok){setTimeout(function(){location.reload()},600);}
      else{if(j.msg){a.title=j.msg;showToast(j.msg,'err');}
        setTimeout(function(){a.innerHTML='✕ 删除'},3000);}
    }).catch(function(){a.innerHTML='✗ 请求失败';
      setTimeout(function(){a.innerHTML='✕ 删除'},3000)});});
  return false;
};
window.setResume=function(cb){
  var was=cb.checked;
  fetch('/api/setresume?on='+(was?1:0)).then(function(r){return r.json()}).then(function(j){
    if(!j.ok){cb.checked=!was;}
  }).catch(function(){cb.checked=!was;});
};
window.favToggle=function(a){
  fetch(a.href).then(function(r){return r.json()}).then(function(j){
    if(!j.ok){a.innerHTML='✗ 失败';setTimeout(function(){location.reload()},800);}
    else if(typeof loadFav==='function'){loadFav();}
  }).catch(function(){location.reload();});
  return false;
};

/* ---------- 外观设置（UI-4 新增）：预设主题 + 自定义主色 ---------- */
var DEFAULT_VARS={
 '--accent':'#075f5e','--accent-2':'#1a8a86','--accent-ink':'#ffffff',
 '--brand-deep':'#164f50','--brand-mid':'#43716e','--brand-edge':'#376e69',
 '--brand-light':'#c4e8df','--toast-edge':'#3a8c83',
 '--ink':'#142b31','--tint':'#e6f3ef','--line':'#cddadb',
 '--warn':'#eb941c','--danger':'#963f38','--muted':'#5d757a'
};
var PRESETS=[
 {id:'teal',name:'墨绿青（默认）',color:'#075f5e',brand:['#075f5e','#1a8a86','#ffffff','#164f50','#43716e','#376e69','#c4e8df','#3a8c83'],extra:{'--tint':'#e6f3ef','--line':'#cddadb','--muted':'#5d757a'}},
 {id:'ocean',name:'深海蓝',color:'#1565c0',brand:['#1565c0','#42a5f5','#ffffff','#0d3b73','#2b6ca8','#1d5791','#cfe4fa','#4a90d9']},
 {id:'violet',name:'雅致紫',color:'#6a3d9a',brand:['#6a3d9a','#9b6dd1','#ffffff','#3d2260','#6b4a94','#553677','#e6d9f5','#8b62bd']},
 {id:'amber',name:'暖橙金',color:'#b45309',brand:['#b45309','#f59e0b','#ffffff','#7c3a06','#b87333','#9a5a1f','#fbe6c8','#d98a2b']},
 {id:'forest',name:'森野绿',color:'#2f6b3a',brand:['#2f6b3a','#6aa84f','#ffffff','#1d4726','#3f7a48','#2c5f34','#dcefd8','#57a05f']},
 {id:'slate',name:'石墨灰',color:'#37474f',brand:['#37474f','#78909c','#ffffff','#263238','#546e7a','#455a64','#dbe4e8','#78909c']}
];
var BRAND_KEYS=['--accent','--accent-2','--accent-ink','--brand-deep','--brand-mid','--brand-edge','--brand-light','--toast-edge'];
/* build 151 (UI-08): 主题不再只派生 8 个品牌变量——--tint / --line / --muted 也按主色派生，
   否则换到暖橙金/石墨灰等主题后卡片底色、边框、次要文字仍是墨绿默认色。
   --muted 用 WCAG 相对亮度校验，白底对比度不足 4.5:1 就继续加深；--warn/--danger 保持语义色。 */
function relLum(hex){var a=hex2rgb(hex);
 function ch(v){v=v/255;return v<=.03928?v/12.92:Math.pow((v+.055)/1.055,2.4);}
 return .2126*ch(a[0])+.7152*ch(a[1])+.0722*ch(a[2]);}
function contrastRatio(h1,h2){var l1=relLum(h1),l2=relLum(h2);
 return (Math.max(l1,l2)+.05)/(Math.min(l1,l2)+.05);}
function pickInk(hex){return contrastRatio(hex,'#ffffff')>=contrastRatio(hex,'#142b31')?'#ffffff':'#142b31';}
function mutedFor(hex){var c=mix(hex,'#ffffff',.30);
 for(var i=0;i<16&&contrastRatio(c,'#ffffff')<4.5;i++)c=mix(c,'#000000',.12);
 return c;}
function defaultVars(){var o={},k;for(k in DEFAULT_VARS)o[k]=DEFAULT_VARS[k];return o;}
function fullVars(brand,extra){var o={},k;for(k in DEFAULT_VARS)o[k]=DEFAULT_VARS[k];
 for(var i=0;i<BRAND_KEYS.length;i++)o[BRAND_KEYS[i]]=brand[i];
 if(extra){for(k in extra)o[k]=extra[k];}
 else{o['--tint']=mix(brand[0],'#ffffff',.90);o['--line']=mix(brand[0],'#ffffff',.72);o['--muted']=mutedFor(brand[0]);}
 return o;}
function currentVars(){var o={},k,s=window.__themeVars||{};
 for(k in DEFAULT_VARS)o[k]=DEFAULT_VARS[k];for(k in s)if(DEFAULT_VARS[k])o[k]=s[k];return o;}
function hex2rgb(h){h=h.replace('#','');if(h.length===3)h=h[0]+h[0]+h[1]+h[1]+h[2]+h[2];
 return [parseInt(h.slice(0,2),16),parseInt(h.slice(2,4),16),parseInt(h.slice(4,6),16)];}
function rgb2hex(a){var s='#';for(var i=0;i<3;i++)s+=('0'+Math.max(0,Math.min(255,Math.round(a[i]))).toString(16)).slice(-2);return s;}
function mix(hex,target,p){var a=hex2rgb(hex),b=hex2rgb(target),o=[];
 for(var i=0;i<3;i++)o[i]=a[i]*(1-p)+b[i]*p;return rgb2hex(o);}
function derive(hex){var a=hex2rgb(hex),lum=.2126*a[0]+.7152*a[1]+.0722*a[2];
 return fullVars([hex,mix(hex,'#ffffff',.38),pickInk(hex),
   mix(hex,'#000000',.55),mix(hex,'#000000',.22),mix(hex,'#000000',.38),
   mix(hex,'#ffffff',.72),mix(hex,'#ffffff',.28)]);}
function preview(v){for(var k in v)document.documentElement.style.setProperty(k,v[k]);}
window.__themeCurrent=null;window.__themeBackup=null;
var themeOldFocus=null;
function closeTheme(){var m=document.getElementById('themeMask');if(m)m.hidden=true;
 if(themeOldFocus&&themeOldFocus.focus)try{themeOldFocus.focus();}catch(e){}
 themeOldFocus=null;}
window.closeTheme=function(){closeTheme();};
/* build 151 (UI-07): 弹窗内可聚焦控件（Tab 焦点圈定用） */
function themeFocusables(){var m=document.getElementById('themeMask');if(!m)return [];
 var els=m.querySelectorAll('button,input,a[href],select,textarea'),out=[];
 for(var i=0;i<els.length;i++){if(!els[i].disabled&&els[i].getClientRects().length>0)out.push(els[i]);}
 return out;}
/* build 151 (UI-07): 预设高亮 + aria-pressed 同步（打开弹窗时按当前配色匹配预设） */
function markPreset(id){var bs=document.querySelectorAll('.theme-preset');
 for(var j=0;j<bs.length;j++){var on=bs[j].getAttribute('data-preset')===id;
  bs[j].className='theme-preset'+(on?' on':'');bs[j].setAttribute('aria-pressed',on?'true':'false');}}
function presetOfCurrent(){var cur=currentVars();
 for(var i=0;i<PRESETS.length;i++){var p=PRESETS[i],hit=true;
  for(var j=0;j<BRAND_KEYS.length;j++){if(String(cur[BRAND_KEYS[j]]||'').toLowerCase()!==String(p.brand[j]).toLowerCase()){hit=false;break;}}
  if(hit)return p.id;}
 return '';}
function openTheme(){
  var m=document.getElementById('themeMask'),box=document.getElementById('themePresets');
  if(!m||!box)return;
  window.__themeBackup=currentVars();window.__themeCurrent=currentVars();
  themeOldFocus=document.activeElement;
  var h='';for(var i=0;i<PRESETS.length;i++){var p=PRESETS[i];
    h+='<button type="button" class="theme-preset" data-preset="'+p.id+'" aria-pressed="false">'
      +'<span class="theme-dot" style="background:'+p.color+'"></span>'+p.name+'</button>';}
  box.innerHTML=h;
  markPreset(presetOfCurrent());
  var c=document.getElementById('themeColor');if(c)c.value=(currentVars()['--accent']||'#075f5e');
  m.hidden=false;
  var cancel=document.getElementById('themeCancel');if(cancel)cancel.focus();
}
function applyPreset(id){for(var i=0;i<PRESETS.length;i++)if(PRESETS[i].id===id){
  window.__themeCurrent=fullVars(PRESETS[i].brand,PRESETS[i].extra);preview(window.__themeCurrent);
  var c=document.getElementById('themeColor');if(c)c.value=PRESETS[i].color;
  markPreset(id);
  return;}}
function saveTheme(){
  var v=window.__themeCurrent||currentVars();
  fetch('/api/settheme?vars='+encodeURIComponent(JSON.stringify(v)))
    .then(function(r){return r.json();}).then(function(j){
      if(j.ok){window.__themeVars=v;showToast('外观已保存','ok');closeTheme();}
      else showToast(j.msg||'保存失败','err');
    }).catch(function(){showToast('保存请求失败','err');});
}
/* build 151 (UI-07): 「恢复默认」只做预览（把当前预览变量设回默认），点「保存」才落盘；
   旧版一点就调 /api/settheme?reset=1 直接写服务器，点「取消」也回不去。 */
function resetTheme(){
  window.__themeCurrent=defaultVars();preview(window.__themeCurrent);
  var c=document.getElementById('themeColor');if(c)c.value=DEFAULT_VARS['--accent'];
  markPreset('teal');
  showToast('已恢复默认配色，点「保存」生效','ok');
}
document.addEventListener('click',function(e){
  var t=e.target&&e.target.closest?e.target.closest('[data-theme-open]'):null;
  if(t){e.preventDefault();openTheme();return;}
  var p=e.target&&e.target.closest?e.target.closest('[data-preset]'):null;
  if(p){e.preventDefault();applyPreset(p.getAttribute('data-preset'));return;}
  var id=e.target&&e.target.id;
  if(id==='themeCancel'||id==='themeMask'){
    if(id==='themeMask'&&e.target!==document.getElementById('themeMask'))return;
    if(window.__themeBackup)preview(window.__themeBackup);closeTheme();return;}
  if(id==='themeSave'){saveTheme();return;}
  if(id==='themeReset'){resetTheme();return;}
},false);
document.addEventListener('input',function(e){
  if(e.target&&e.target.id==='themeColor'){
    window.__themeCurrent=derive(e.target.value);preview(window.__themeCurrent);
    markPreset('');}
},false);
document.addEventListener('keydown',function(e){
  var m=document.getElementById('themeMask');if(!m||m.hidden)return;
  if(e.key==='Escape'){e.preventDefault();if(window.__themeBackup)preview(window.__themeBackup);closeTheme();return;}
  /* build 151 (UI-07): Tab 焦点圈定在弹窗内，不再跑到遮罩后面的页面控件 */
  if(e.key==='Tab'){e.preventDefault();var f=themeFocusables();if(!f.length)return;
    var idx=-1;for(var i=0;i<f.length;i++)if(f[i]===document.activeElement){idx=i;break;}
    var nx=e.shiftKey?(idx<=0?f.length-1:idx-1):(idx<0||idx>=f.length-1?0:idx+1);
    try{f[nx].focus();}catch(err){}
  }
},true);

/* ---------- 首屏初始化 ---------- */
function boot(){window.applyNavCurrent();}
if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',boot);
else boot();
})();
