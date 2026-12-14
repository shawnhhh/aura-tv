'use strict';
let pairing=location.hash.slice(1),session='',tab='sources',protocol='WebDAV',directoryPage=0,sourcePoll=0,toastTimer,personalRefreshToken=0,directoryBrowseToken=0,moduleEpoch=0,formRevision=0,sourceFormRevision=0,browsedConnection=null,browsedPath="",browseParent=null;
history.replaceState(null,'',location.pathname);
const $=s=>document.querySelector(s);
const status=$('#status');
const managementStorage='herrin-management-session';
function savedManagement(){try{return sessionStorage.getItem(managementStorage)||''}catch(_){return ''}}
function rememberManagement(value){try{if(value)sessionStorage.setItem(managementStorage,value);else sessionStorage.removeItem(managementStorage)}catch(_){}}
let lastActivityPing=-Infinity;
function phoneActivity(event){
 if(!event.isTrusted||!session||document.hidden||performance.now()-lastActivityPing<15000)return;
 lastActivityPing=performance.now();
 call('/session/activity').catch(()=>{lastActivityPing=-Infinity});
}
for(const event of ['pointerdown','touchstart','input','keydown','scroll'])
 document.addEventListener(event,phoneActivity,{capture:true,passive:true});

const busyOwners=new Map(),inFlightRequests=new Set();
function notice(message,owner){
 // A background request must never display a result in a different module or ended session.
 if(!session||$('#manager').hidden||owner!==tab)return;
 const el=$('#module-toast');el.textContent=message;el.hidden=false;
 clearTimeout(toastTimer);toastTimer=setTimeout(()=>{el.hidden=true},2400);
}
function toast(ok,owner){notice(ok?'成功':'失败',owner)}
function releaseBusy(button){if(busyOwners.delete(button))button.disabled=false}
function beginBusy(button){
 const owner=Symbol(),epoch=moduleEpoch,authorizedSession=session;busyOwners.set(button,owner);button.disabled=true;
 return ()=>{if(busyOwners.get(button)!==owner)return;busyOwners.delete(button);
  if(epoch===moduleEpoch&&authorizedSession===session)button.disabled=false};
}
function advanceModuleScope(ending=false){
 moduleEpoch++;sourcePoll++;
 for(const button of [...busyOwners.keys()])releaseBusy(button);
 for(const request of inFlightRequests){
  if(request.path!=='/pair'&&request.path!=='/end'&&(ending||request.path!=='/personal/save'&&!request.path.startsWith('/diagnostics/export')))request.controller.abort();
 }
}
async function call(path,data={}){
 const requestedSession=session,requestedModule=moduleEpoch;
 const stale=()=>path!=='/pair'&&(requestedSession!==session||(path!=='/personal/save'&&!path.startsWith('/diagnostics/export')&&requestedModule!==moduleEpoch));
 const request={path,controller:new AbortController()};inFlightRequests.add(request);
 const deadline=setTimeout(()=>request.controller.abort(),30000);
 try{
  const r=await fetch(path,{method:'POST',headers:{'Content-Type':'application/json','X-Herrin-Session':session},
   body:JSON.stringify(data),cache:'no-store',credentials:'omit',signal:request.controller.signal});
  const json=await r.json();
  if(stale())throw Object.assign(Error('STALE_SESSION'),{stale:true});
  if(!json||typeof json!=='object'||Array.isArray(json))throw Error('INVALID_JSON_RESPONSE');
  if(!r.ok)throw Error(json.code||('HTTP_'+r.status));
  return json;
 }catch(error){
  if(stale())error.stale=true;
  if(!error.stale)console.warn('HERRIN request failed',path,error.name);
  throw error;
 }finally{clearTimeout(deadline);inFlightRequests.delete(request)}
}
function busy(button,enabled){button.disabled=enabled}
function button(parent,label,action){
 const b=document.createElement('button'),owner=parent.closest('#nas')?'nas':tab;b.type='button';b.textContent=label;
 b.onclick=async()=>{if(b.disabled)return;const finish=beginBusy(b);try{await action()}catch(error){if(!error.stale)toast(false,owner)}finally{finish()}};
 parent.append(b);return b;
}
function switchTab(target){
 advanceModuleScope();closePersonalDirectory();tab=target;
 document.querySelectorAll('[data-tab]').forEach(b=>b.classList.toggle('selected',b.dataset.tab===target));
 for(const name of ['sources','nas','tmdb','live','diagnostics'])$('#'+name).hidden=name!==target;
 clearTimeout(toastTimer);$('#module-toast').hidden=true;
 if(target==='nas')refreshPersonal().catch(error=>{if(!error.stale)toast(false,'nas')});
 if(target==='diagnostics'){refreshDiagnostics();pollDiagnosticExport()}
}
document.querySelectorAll('[data-tab]').forEach(b=>b.onclick=()=>switchTab(b.dataset.tab));
async function openManagement(){
  pairing='';status.textContent='';
  const config=await call('/status');
  $('#sources [name=url]').value=config.tvbox||'';
  $('#live [name=m3u]').value=config.m3u||'';
  $('#live [name=epg]').value=config.epg||'';
  $('#trust').hidden=true;$('#manager').hidden=false;
  switchTab('sources');
}
async function resumeManagement(){
 const saved=savedManagement();
 if(!saved||session)return;
 session=saved;
 try{await call('/session/resume');await openManagement()}
 catch(error){
  if(error.message==='SESSION_EXPIRED'||error.message==='HTTP_403'){
   rememberManagement('');status.textContent=pairing?'请在电视确认配对':'管理会话已结束，请在电视重新配对';
  }else status.textContent='暂时无法连接电视，可刷新重连';
  session='';
 }
}
$('#pair').onclick=async()=>{
 if($('#pair').disabled)return;
 const b=$('#pair');busy(b,true);
 try {
  while(!session){
   const p=await call('/pair',{pairing});session=p.session||'';
   if(!session){status.textContent='请在电视确认配对';await new Promise(r=>setTimeout(r,1500))}
  }
  rememberManagement(session);
  await openManagement();
 }catch(error){
  if(!error.stale){
   if(session)status.textContent='连接失败，请重试';
   else if(error.message==='PAIRING_EXPIRED')status.textContent='二维码已失效，请在电视重新生成后再扫码';
   else status.textContent='配对失败，请在电视重新扫码';
  }
 }finally{busy(b,false)}
};
async function watchSource(id,ownerModule,ownerForm){
 const ticket=++sourcePoll,started=Date.now();
 const current=()=>session&&ticket===sourcePoll&&ownerModule===moduleEpoch&&ownerForm===sourceFormRevision&&tab==='sources';
 while(current()){
  if(Date.now()-started>50000){notice('仍在处理，请稍后查看','sources');return}
  const r=await call('/sources/status',{importId:id});
  if(!current())return;
  if(r.state==='ACTIVE'){
   const saved=await call('/status');
   if(current()){$('#sources [name=url]').value=saved.tvbox||'';toast(true,'sources')}
   return;
  }
  if(['FAILED','SUPERSEDED'].includes(r.state)){toast(false,'sources');return}
  await new Promise(r=>setTimeout(r,1100));
 }
}
$('#sources').addEventListener('input',()=>{
 sourceFormRevision++;sourcePoll++;releaseBusy($('#sources button[type=submit]'));
 for(const request of inFlightRequests)if(request.path==='/sources/status')request.controller.abort();
 if(tab==='sources'){clearTimeout(toastTimer);$('#module-toast').hidden=true}
});
$('#sources').onsubmit=async e=>{
 e.preventDefault();const b=e.target.querySelector('button[type=submit]');if(b.disabled)return;
 const ownerModule=moduleEpoch,ownerForm=sourceFormRevision,finish=beginBusy(b);
 try{const r=await call('/sources',{url:e.target.elements.url.value});if(!r.importId)throw Error('MISSING_IMPORT_ID');
  if(ownerModule===moduleEpoch&&ownerForm===sourceFormRevision)await watchSource(r.importId,ownerModule,ownerForm)}
 catch(error){if(!error.stale&&ownerModule===moduleEpoch&&ownerForm===sourceFormRevision)toast(false,'sources')}finally{finish()}
};
$('#tmdb').onsubmit=async e=>{
 e.preventDefault();const b=e.target.querySelector('button[type=submit]');if(b.disabled)return;const finish=beginBusy(b);
 const token=e.target.elements.token,submitted=token.value;
 try{await call('/tmdb',{token:submitted});if(token.value===submitted)token.value='';toast(true,'tmdb')}
 catch(error){if(!error.stale)toast(false,'tmdb')}finally{finish()}
};
$('#live').onsubmit=async e=>{
 e.preventDefault();const b=e.target.querySelector('button[type=submit]');if(b.disabled)return;const finish=beginBusy(b);
 try{await call('/live',{m3u:e.target.elements.m3u.value,epg:e.target.elements.epg.value});toast(true,'live')}
 catch(error){if(!error.stale)toast(false,'live')}finally{finish()}
};
function switchProtocol(next){
 advanceModuleScope();formRevision++;protocol=next;document.querySelectorAll('[data-personal-tab]').forEach(b=>b.classList.toggle('selected',b.dataset.personalTab===next));
 const f=$('#personal-edit');f.reset();f.elements.id.value='';f.elements.protocol.value=next==='SMB'?'smb':'https';
 f.elements.address.placeholder=next==='SMB'?'IP 或域名':'http:// 或 https://';
 $('#smb-port').hidden=false;f.elements.port.disabled=false;f.elements.port.value=next==='SMB'?'445':'';
 $('#personal-cancel').hidden=true;f.querySelector('button[type=submit]').textContent='添加';
 closePersonalDirectory();
}
document.querySelectorAll('[data-personal-tab]').forEach(b=>b.onclick=()=>{switchProtocol(b.dataset.personalTab);refreshPersonal().catch(error=>{if(!error.stale)toast(false,'nas')})});
$('#personal-cancel').onclick=()=>switchProtocol(protocol);
async function personal(path,data={}){
 const r=await call('/personal'+path,data);if(r.ok===false)throw Error('PERSONAL_FAILED');return r;
}
async function refreshPersonal(){
 const ticket=++personalRefreshToken,requestedProtocol=protocol;
 const data=await personal('',{});
 if(!session||ticket!==personalRefreshToken||requestedProtocol!==protocol||tab!=='nas')return;
 const list=$('#personal-connections');
 closePersonalDirectory();
 list.replaceChildren();
 for(const c of data.connections||[]){
  if((c.protocol==='smb')!==(protocol==='SMB'))continue;
  const row=document.createElement('div');row.className='connection';row.dataset.connection=c.id;
  const name=document.createElement('span');name.className='name';name.textContent=c.name+(c.enabled?' · 启用':' · 停用');row.append(name);
  const actions=document.createElement('div');actions.className='actions';row.append(actions);
  button(actions,'编辑',()=>{const f=$('#personal-edit');switchProtocol(protocol);
   for(const key of ['id','name','username','path','domain','encryption'])f.elements[key].value=c[key]||'';
   f.elements.address.value=protocol==='SMB'?c.host:(c.address||'');
   f.elements.port.value=c.port||'';
   $('#personal-cancel').hidden=false;f.querySelector('button[type=submit]').textContent='保存';
  });
  if(c.enabled)button(actions,'浏览目录',()=>{
   if(browsedConnection===c.id){closePersonalDirectory();return}
   closePersonalDirectory();
   browsedConnection=c.id;browsedPath=c.path||'';
   row.append($('#personal-browser'));$('#personal-browser').hidden=false;
   showPersonalDirectory();
  });
  const failed=(data.folders||[]).find(folder=>folder.connection===c.id&&folder.enabled&&['timeout','offline','cancelled'].includes(folder.state));
  if(c.enabled&&failed){
   name.textContent+=failed.state==='timeout'?' · 目录读取超时':failed.state==='cancelled'?' · 扫描已取消':' · 目录读取失败';
   button(actions,'重新扫描',async()=>{await personal('/refresh',{id:failed.id});await refreshPersonal();toast(true,'nas')});
  }
  button(actions,c.enabled?'停用':'启用',async()=>{await personal('/toggle',{id:c.id});await refreshPersonal();toast(true,'nas')});
  button(actions,'删除',async()=>{if(!confirm('确定删除？'))return;await personal('/delete',{id:c.id,confirmed:true});await refreshPersonal();toast(true,'nas')});
  list.append(row);
 }
}
$('#personal-edit').addEventListener('input',()=>{formRevision++});
function personalDraft(f, selectedProtocol){
 const data=Object.fromEntries(new FormData(f));
 if(selectedProtocol==='SMB'){data.protocol='smb';data.host=data.address;delete data.address;data.port=Number(data.port)||445}
 else {data.protocol='https';delete data.host;data.port=Number(data.port)||''}
 if(data.id&&!data.password)delete data.password;
 return data;
}
$('#personal-edit').onsubmit=async e=>{
 e.preventDefault();const f=e.target,b=f.querySelector('button[type=submit]'),requestedProtocol=protocol,requestedModule=moduleEpoch,requestedForm=formRevision;if(b.disabled)return;const finish=beginBusy(b);
 try{
  const data=personalDraft(f,requestedProtocol);
  const result=await personal('/save',data);
  if(requestedForm===formRevision&&requestedProtocol===protocol&&f.elements.password.value===data.password)f.elements.password.value='';
  if(!session||requestedModule!==moduleEpoch||requestedForm!==formRevision||requestedProtocol!==protocol||tab!=='nas')return;
  f.reset();f.elements.id.value='';f.elements.protocol.value=protocol==='SMB'?'smb':'https';
  f.elements.port.value=protocol==='SMB'?'445':'';
  $('#personal-cancel').hidden=true;f.querySelector('button[type=submit]').textContent='添加';
  await refreshPersonal();
  if(!session||requestedModule!==moduleEpoch||requestedForm!==formRevision||requestedProtocol!==protocol||tab!=='nas')return;
  toast(true,'nas');
 }catch(error){
  if(!error.stale&&requestedModule===moduleEpoch)toast(false,'nas');
 }finally{finish()}
};
function closePersonalDirectory(){
 directoryBrowseToken++;browsedConnection=null;browsedPath='';directoryPage=0;browseParent=null;
 const browser=$('#personal-browser');browser.hidden=true;$('#nas').append(browser);
 $('#personal-directories').replaceChildren();
}
function renderDirectories(result){
 $('#personal-current-path').textContent=result.displayPath||'/'+browsedPath;
 browseParent=result.parent??null;
 $('#personal-parent').hidden=browseParent===null;
 const el=$('#personal-directories');el.replaceChildren();
 for(const item of result.files||[]){
  if(item.directory)button(el,item.name,()=>{browsedPath=item.path;directoryPage=0;showPersonalDirectory()});
  else {const file=document.createElement('div');file.textContent=item.name;el.append(file)}
 }
 $('#personal-directory-previous').hidden=directoryPage===0;
 $('#personal-directory-next').hidden=(directoryPage+1)*100>=(result.total||0);
}
function showPersonalDirectory(){
 browsePersonal().catch(error=>{if(!error.stale && browsedConnection)toast(false,'nas')});
}
async function browsePersonal(){
 if(!browsedConnection)return;
 const ticket=++directoryBrowseToken,id=browsedConnection,path=browsedPath,page=directoryPage;
 $('#personal-current-path').textContent='/'+path;
 $('#personal-parent').hidden=true;
 $('#personal-directory-previous').hidden=true;
 $('#personal-directory-next').hidden=true;
 $('#personal-directories').replaceChildren();
 try{
  const result=await personal('/browse',{id,path,offset:page*100});
  if(ticket!==directoryBrowseToken||id!==browsedConnection||tab!=='nas')return;
  renderDirectories(result);
 }catch(error){if(ticket===directoryBrowseToken&&browsedConnection===id)throw error}
}
$('#personal-parent').onclick=()=>{if(browseParent===null)return;browsedPath=browseParent;directoryPage=0;showPersonalDirectory()};
$('#personal-directory-previous').onclick=()=>{directoryPage=Math.max(0,directoryPage-1);showPersonalDirectory()};
$('#personal-directory-next').onclick=()=>{directoryPage++;showPersonalDirectory()};
$('#end').onclick=async()=>{
 directoryBrowseToken++;personalRefreshToken++;
 const ending=call('/end');session='';rememberManagement('');resetDiagnosticExport();advanceModuleScope(true);
 clearTimeout(toastTimer);$('#module-toast').hidden=true;$('#manager').hidden=true;status.textContent='会话已结束';
 // The old logout response has no authority to close a subsequently paired session.
 try{await ending}catch(_){/* The local session is closed even if the TV is unreachable. */}
};
window.addEventListener('pageshow',resumeManagement);
switchProtocol('WebDAV');


const diagnosticModules={
 STARTUP:'启动',PERFORMANCE:'性能',NAVIGATION:'导航与搜索',FOCUS:'焦点',DETAIL:'节点与详情',
 AUTHORIZATION:'授权',PLAYBACK:'播放',PERSONAL:'媒体库',SCRAPING:'刮削',CLASSIFICATION:'分类',
 GROUPING:'聚合',SUBTITLES:'字幕与音轨',SETTINGS:'设置与同步',EXCEPTIONS:'异常'
};
for(const [id,label] of Object.entries(diagnosticModules)){
 const option=document.createElement('option');option.value=id;option.textContent=label;
 $('#diagnostic-module').append(option);
}
let visibleDiagnostics=[],diagnosticRefresh=0,diagnosticPending=false,diagnosticFilterTimer;
function diagnosticFilters(){
 const after=new Date($('#diagnostic-after').value).getTime();
 return {module:$('#diagnostic-module').value,level:$('#diagnostic-level').value,
  operation:$('#diagnostic-operation').value.trim(),query:$('#diagnostic-query').value.trim(),
  afterMs:Number.isFinite(after)?after:0};
}
function diagnosticStatus(value){if(tab==='diagnostics')$('#diagnostic-status').textContent=value}
async function copyDiagnostic(value){
 try{await navigator.clipboard.writeText(value);diagnosticStatus('已复制')}
 catch(_){
  const text=document.createElement('textarea');text.value=value;text.readOnly=true;
  $('#diagnostic-events').prepend(text);text.select();diagnosticStatus('请选择并复制文本');
 }
}
async function refreshDiagnostics(){
 if(!session||tab!=='diagnostics'||diagnosticPending||document.visibilityState==='hidden')return;
 const current=++diagnosticRefresh,epoch=moduleEpoch;
 diagnosticPending=true;
 try{
  const result=await call('/diagnostics/view',diagnosticFilters());
  if(current!==diagnosticRefresh||epoch!==moduleEpoch||tab!=='diagnostics')return;
  const device=result.device;
  $('#diagnostic-device').textContent=`${device.manufacturer} ${device.model} · Android ${device.android}
${result.version} · ${result.sha}
${device.player} · ${(result.retainedBytes/1048576).toFixed(1)} MB · 待写入 ${result.queueDepth} · 待记录丢弃 ${result.queueDropsPending}`;
  visibleDiagnostics=result.events||[];
  const stats=result.remotePerformance;
  const startup=visibleDiagnostics.find(event=>event.event==='HOME_INTERACTIVE')?.fields;
  const metrics=$('#diagnostic-performance');
  const show=part=>part?.samples?`P50 ${(part.p50/1000).toFixed(1)} / P95 ${(part.p95/1000).toFixed(1)} ms`:'暂无样本';
  metrics.hidden=!stats&&!startup;
  metrics.textContent=[
   stats&&`遥控器累计 ${stats.eventCount} 个事件 · ${stats.displayMode}
本次统计 ${stats.coverage?.retainedInputs??'—'} 个输入 · 焦点未观测 ${stats.coverage?.focusNotObserved??'—'} · 已更新焦点但未观测绘制 ${stats.coverage?.drawNotObservedAfterFocus??'—'}
系统分发 ${show(stats.delivery)} · 应用处理 ${show(stats.dispatch)}
焦点更新 ${show(stats.focus)} · 焦点 CPU 绘制 ${show(stats.focusCpuDraw)}
超预算窗口帧 ${stats.recentLongWindowFrames??stats.longWindowFrames}/${stats.windowFrame?.samples??'—'} · 面板呈现时间未观测`,
   startup&&`最近一次启动 · 首次 CPU 绘制 ${startup.FIRST_DRAW_MS} ms · 首页可操作 ${startup.MS} ms`
  ].filter(Boolean).join('\n');

  const list=$('#diagnostic-events');
  const open=new Set([...list.querySelectorAll('details[open]')].map(el=>el.dataset.event));
  const fragment=document.createDocumentFragment();
  for(const event of visibleDiagnostics){
   const entry=document.createElement('details');entry.dataset.event=event.id;entry.open=open.has(event.id);
   const heading=document.createElement('summary');
   heading.textContent=`${new Date(event.wallMs).toLocaleTimeString()} ${event.level} · ${diagnosticModules[event.module]||event.module} · ${event.event}`;
   const content=document.createElement('pre');content.textContent=JSON.stringify(event,null,2);
   entry.append(heading,content);
   button(entry,'复制此条',()=>copyDiagnostic(content.textContent));
   button(entry,'此会话时间线',()=>{
    $('#diagnostic-operation').value=event.session;refreshDiagnostics();
   });
   fragment.append(entry);
  }
  list.replaceChildren(fragment);
  diagnosticStatus(`最近 ${visibleDiagnostics.length} 条。历史完整范围可通过 ZIP 导出。`);
 }catch(error){if(!error.stale)diagnosticStatus('读取失败，请刷新')}
 finally{diagnosticPending=false}
}
const diagnosticTimer=setInterval(()=>refreshDiagnostics(),4500);
window.addEventListener('pagehide',()=>clearInterval(diagnosticTimer));
document.addEventListener('visibilitychange',()=>refreshDiagnostics());
for(const id of ['module','level','operation','query','after']){
 $('#diagnostic-'+id).addEventListener('input',()=>{
  clearTimeout(diagnosticFilterTimer);diagnosticFilterTimer=setTimeout(refreshDiagnostics,275);
 });
}
$('#diagnostic-refresh').onclick=refreshDiagnostics;
$('#diagnostic-copy').onclick=()=>copyDiagnostic(visibleDiagnostics.map(event=>JSON.stringify(event)).join('\n'));
let exportJob=null,exportStarting=false,exportPolling=false,exportTimer;
const exportLink=$('#diagnostic-download');
function exportStatus(text){$('#diagnostic-export-status').textContent=text}
function exportButtons(blocked){
 $('#diagnostic-export').disabled=blocked;
 $('#diagnostic-export-session').disabled=blocked;
}
function hideExportLink(){exportLink.hidden=true;exportLink.removeAttribute('href')}
function resetDiagnosticExport(){
 clearTimeout(exportTimer);exportJob=null;hideExportLink();exportButtons(false);
}
function exportError(error){
 if(['HTTP_403','SESSION_EXPIRED'].includes(error.message))return '会话已失效，请重新配对';
 if(error.message==='EXPORT_EXPIRED')return '报告已失效，请重新导出';
 if(error.message==='EXPORT_BUSY')return '电视已有导出任务，请稍后再试';
 return '无法联系电视，正在重新查询导出状态';
}
async function pollDiagnosticExport(){
 clearTimeout(exportTimer);
 const job=exportJob;
 if(!job||!session||tab!=='diagnostics'||exportPolling||document.visibilityState==='hidden')return;
 exportPolling=true;
 try{
  const result=await call('/diagnostics/export/status',{job:job.id});
  if(exportJob!==job)return;
  if(result.phase==='READY'){
   const interrupted=job.clicked;
   if(interrupted||!exportLink.hasAttribute('href')||Date.now()-job.issued>75000){
    const ticket=await call('/diagnostics/export/ticket',{job:job.id});
    if(exportJob!==job)return;
    if(!/^\/diagnostics\/download\?ticket=[a-f0-9-]{36}$/.test(ticket.download))throw Error('INVALID_DOWNLOAD');
    exportLink.href=ticket.download;exportLink.hidden=false;job.issued=Date.now();job.clicked=false;
   }
   if(interrupted)job.interrupted=true;
   exportStatus(job.interrupted?'传输中断，可点链接重新下载':'报告已就绪，请点下方链接保存 ZIP');
  }else{
   hideExportLink();
   if(result.phase==='COLLECTING')exportStatus('正在收集日志…');
   if(result.phase==='COMPRESSING')exportStatus('正在生成 ZIP…');
   if(result.phase==='DOWNLOADING')exportStatus('正在下载…');
   if(result.phase==='SENT'){
    resetDiagnosticExport();exportStatus('电视已传输 ZIP，请在 Safari 下载列表确认保存结果');
   }
   if(result.phase==='FAILED'){
    const cause={COLLECTING:'读取诊断日志或媒体清单失败',COMPRESSING:'生成 ZIP 失败',
     FILE:'无法读取已生成的 ZIP',TIMEOUT:'生成报告超时'}[result.failure]||'导出失败';
    resetDiagnosticExport();exportStatus(cause);
   }
  }
 }catch(error){
  if(exportJob===job&&!error.stale&&error.message!=='EXPORT_NOT_READY'){
   if(['HTTP_403','SESSION_EXPIRED','EXPORT_EXPIRED'].includes(error.message))resetDiagnosticExport();
   exportStatus(exportError(error));
  }
 }finally{
  exportPolling=false;
  if(exportJob===job)exportTimer=setTimeout(pollDiagnosticExport,1800);
 }
}
exportLink.onclick=()=>{
 if(!exportJob||exportJob.clicked)return false;
 exportJob.clicked=true;exportStatus('正在下载…');
 // Leave href in place while the browser begins its native navigation.
 clearTimeout(exportTimer);exportTimer=setTimeout(pollDiagnosticExport,1800);
 return true;
};
document.addEventListener('visibilitychange',()=>{if(!document.hidden)pollDiagnosticExport()});
window.addEventListener('pageshow',pollDiagnosticExport);
async function prepareDiagnosticExport(scoped){
 if(exportStarting||exportJob)return;
 const operation=scoped?diagnosticFilters().operation:'';
 if(scoped&&!/^[a-f0-9-]{36}$/.test(operation)){exportStatus('请选择会话');return}
 exportStarting=true;exportButtons(true);hideExportLink();exportStatus('正在收集日志…');
 try{
  const reply=await call('/diagnostics/export',{operation,includeMedia:$('#diagnostic-inventory').checked});
  exportJob={id:reply.job,issued:0,clicked:false};
  pollDiagnosticExport();
 }catch(error){
  exportButtons(false);
  if(!error.stale)exportStatus(['HTTP_403','SESSION_EXPIRED','EXPORT_BUSY'].includes(error.message)?exportError(error):'无法开始导出，请重试');
 }finally{exportStarting=false}
}
$('#diagnostic-export').onclick=()=>prepareDiagnosticExport(false);
$('#diagnostic-export-session').onclick=()=>prepareDiagnosticExport(true);
$('#diagnostic-clear').onclick=async()=>{
 if(!window.confirm('清空电视保留的诊断日志？'))return;
 try{
  const {confirmation}=await call('/diagnostics/clear/prepare');
  if(!window.confirm('再次确认清空诊断日志？'))return;
  await call('/diagnostics/clear',{confirmation});resetDiagnosticExport();exportStatus('');refreshDiagnostics();
 }catch(error){if(!error.stale)diagnosticStatus('清空失败')}
};
