'use strict';
const {chromium}=require('playwright');
const fs=require('fs');
const assert=require('assert');
const path=require('path');
const crypto=require('crypto');
const {execFileSync}=require('child_process');

const evidence=process.env.HERRIN_BROWSER_EVIDENCE_DIR||path.resolve(__dirname,'../build/phone-center-browser');
fs.mkdirSync(evidence,{recursive:true});

(async()=>{
 const browser=await chromium.launch({executablePath:process.env.HERRIN_CHROMIUM_PATH||'/usr/bin/chromium',headless:true,args:['--no-sandbox','--disable-dev-shm-usage']});
 try{
  const page=await browser.newPage({viewport:{width:393,height:852},deviceScaleFactor:1});
  const configRoot=path.resolve(__dirname,'../app/src/main/assets/config');
  const inputs=new Map(['center.html','center.js','center.css'].map(name=>[name,fs.readFileSync(path.join(configRoot,name))]));
  const sourceHashes=Object.fromEntries([...inputs].map(([name,bytes])=>['android-tv/app/src/main/assets/config/'+name,crypto.createHash('sha256').update(bytes).digest('hex')]));
  sourceHashes['android-tv/scripts/phone_center_browser_test.cjs']=crypto.createHash('sha256').update(fs.readFileSync(__filename)).digest('hex');
  const sourceSha=execFileSync('git',['rev-parse','HEAD'],{cwd:path.resolve(__dirname,'../..'),encoding:'utf8'}).trim();
  const requests=[],errors=[],connections=[],folders=[];
  let holdInitialStatus=true,releaseInitialStatus=()=>{},notifyInitialStatus=()=>{};
  let nextId=0,sourceState='ACTIVE',holdSourceStatus=false,releaseSourceStatus=()=>{},notifySourceStatus=()=>{};
  let holdBrowse=false,releaseBrowse=()=>{},notifyBrowse=()=>{};
  let holdTmdb=false,releaseTmdb=()=>{},notifyTmdb=()=>{};
  let holdSave=false,releaseSave=()=>{},notifySave=()=>{};
  page.on('pageerror',e=>errors.push(e.message));
  await page.route('http://herrin.test/**',async route=>{
   const req=route.request(),url=new URL(req.url());
   if(req.method()==='GET'){
    const file=url.pathname==='/'?'center.html':url.pathname.slice(1);
    await route.fulfill({status:200,contentType:file.endsWith('.js')?'application/javascript':file.endsWith('.css')?'text/css':'text/html',body:inputs.get(file)||fs.readFileSync(path.join(configRoot,file))});
    return;
   }
   const body=JSON.parse(req.postData());requests.push({path:url.pathname,body,headers:req.headers()});
   let response={ok:true};
   if(url.pathname==='/pair')response={session:'mock-management',pending:false};
   if(url.pathname==='/status'){if(holdInitialStatus){notifyInitialStatus();await new Promise(resolve=>{releaseInitialStatus=resolve});holdInitialStatus=false}response={tvbox:'',m3u:'',epg:''}};
   if(url.pathname==='/tmdb'){if(holdTmdb){notifyTmdb();await new Promise(resolve=>{releaseTmdb=resolve});holdTmdb=false}response={ok:true}}
   if(url.pathname==='/personal')response={ok:true,connections,folders,media:[],progress:''};
   if(url.pathname==='/personal/save'){
    if(holdSave){notifySave();await new Promise(resolve=>{releaseSave=resolve});holdSave=false}
    const id=body.id||'fixture-'+(++nextId);
    const scheme=body.protocol==='smb'?'smb':new URL(body.address).protocol.slice(0,-1);
    const item={id,name:body.name,protocol:scheme,address:body.address||body.host,host:body.host||new URL(body.address).hostname,
      port:body.port|| (scheme==='https'?443:80),username:body.username||'',domain:body.domain||'',
      encryption:body.encryption==='true'||body.encryption===true,path:body.path||'',enabled:true};
    const i=connections.findIndex(c=>c.id===id);if(i<0)connections.push(item);else connections[i]=item;
    if(!folders.some(f=>f.connection===id&&f.path===item.path))folders.push({id:'folder-'+folders.length,connection:id,path:item.path,type:'auto',enabled:true});
    response={ok:true,id,path:item.path,folderId:folders.find(f=>f.connection===id&&f.path===item.path).id,files:[{name:'Movies',path:'Movies'}],total:1};
   }
   if(url.pathname==='/personal/refresh'){
    const existing=folders.find(folder=>folder.id===body.id);
    if(existing)existing.state='scanning';
   }
   if(url.pathname==='/personal/browse'){
    if(holdBrowse){notifyBrowse();await new Promise(resolve=>{releaseBrowse=resolve});holdBrowse=false}
    const root=connections.find(c=>c.id===body.id).path||'';
    response={ok:true,path:body.path,displayPath:'/'+body.path,parent:body.path===root?null:root,
     files:body.path===root?[{name:'Drama',path:root+'/Drama',directory:true},
        {name:'Movie.mkv',path:root+'/Movie.mkv',directory:false}]:[],total:body.path===root?2:0};
   }
   if(url.pathname==='/personal/folder'){
    folders.push({id:'folder-'+folders.length,connection:body.connection,path:body.path,type:body.type,enabled:true});
    response={ok:true};
   }
   if(url.pathname==='/personal/folder/delete'){
    const i=folders.findIndex(f=>f.id===body.id);if(i>=0)folders.splice(i,1);
   }
   if(url.pathname==='/sources')response={ok:true,importId:'mock-import'};
   if(url.pathname==='/sources/status'){
    if(holdSourceStatus){
     notifySourceStatus();
     await new Promise(resolve=>{releaseSourceStatus=resolve});
     holdSourceStatus=false;
    }
    response={state:sourceState};
   }
   if(url.pathname==='/end'){
    await route.fulfill({status:503,contentType:'application/json',body:JSON.stringify({code:'TV_UNREACHABLE'})});
    return;
   }
   await route.fulfill({status:200,contentType:'application/json',body:JSON.stringify(response)});
  });

  await page.goto('http://herrin.test/#mock-pairing');
  assert.strictEqual(await page.getByText('局域网快速配置').count(),0);
  assert.strictEqual(await page.locator('#verified').count(),0,'H-086 plain HTTP flow removes TLS fingerprint confirmation checkbox');
  const initialStatusRequested=new Promise(resolve=>{notifyInitialStatus=resolve});
  await page.locator('#pair').click();await initialStatusRequested;
  assert(await page.locator('#manager').isHidden(),'initial status must be ready before editable forms can be overwritten');
  releaseInitialStatus();await page.locator('#manager').waitFor({state:'visible'});
  assert(!page.url().includes('#'),'pairing capability must leave address bar');
  assert.strictEqual(await page.locator('#module-content').evaluate(el=>getComputedStyle(el).backgroundColor),'rgb(16, 16, 16)');
  for(const tab of ['sources','live','nas','tmdb']){
   await page.locator('[data-tab='+tab+']').click();await page.locator('#'+tab).waitFor({state:'visible'});
  }
  assert.strictEqual(await page.locator('#tmdb [name=token]').count(),1,'mobile center supports direct TMDB token input');
  assert.strictEqual(await page.getByText('检测 TMDB 连通性').count(),0,'TMDB connectivity test button must be removed');
  await page.locator('#tmdb [name=token]').fill('mock-tmdb-token');
  await page.locator('#tmdb button[type=submit]').click();
  await page.locator('#module-toast').waitFor({state:'visible'});
  assert.strictEqual(await page.locator('#tmdb [name=token]').inputValue(),'');
  assert(requests.some(r=>r.path==='/tmdb'&&r.body.token==='mock-tmdb-token'));
  assert(!requests.some(r=>r.path==='/tmdb/test'));

  await page.locator('[data-tab=nas]').click();
  assert.strictEqual(await page.locator('#cloud,#smb,#batch-urls,#batch-save').count(),0,'old cloud/batch forms must remain removed');
  const f=page.locator('#personal-edit');
  await f.locator('[name=name]').fill('我的阿里云盘');
  assert.deepStrictEqual(await f.locator('label input').evaluateAll(nodes=>nodes.map(n=>n.name)),['name','address','port','path','username','password']);
  await f.locator('[name=port]').fill('8080');
  await f.locator('[name=path]').fill('Movies');
  await f.locator('[name=address]').fill('http://nas.example:8080/dav');
  await f.locator('[name=username]').fill('test');
  await f.locator('[name=password]').fill('dav-secret');
  await f.locator('button[type=submit]').click();
  const saved=page.locator('[data-connection=fixture-1]');
  await saved.waitFor({state:'visible'});
  assert(await page.locator('#personal-browser').isHidden(),'Directory browsing starts collapsed');
  assert.strictEqual(await f.locator('[name=id]').inputValue(),'');
  assert(requests.some(r=>r.path==='/personal/save'&&r.body.address==='http://nas.example:8080/dav'&&r.body.password==='dav-secret'));
  assert(!requests.some(r=>r.path==='/personal/folder'),'Add must not require a second import request');
  folders[0].state='timeout';
  await page.locator('[data-tab=nas]').click();
  await saved.getByText(/目录读取超时/).waitFor();
  await saved.getByRole('button',{name:'重新扫描'}).click();
  await saved.getByRole('button',{name:'重新扫描'}).waitFor({state:'hidden'});
  assert.strictEqual(requests.filter(r=>r.path==='/personal/refresh'&&r.body.id===folders[0].id).length,1);
  assert(requests.some(r=>r.path==='/personal/save'&&r.body.name==='我的阿里云盘'&&r.body.port===8080&&r.body.path==='Movies'));
  await saved.getByRole('button',{name:'浏览目录'}).click();
  await saved.getByText('Movie.mkv',{exact:true}).waitFor();
  await saved.getByRole('button',{name:'Drama'}).click();
  await saved.getByRole('button',{name:'上级目录'}).click();
  await saved.getByText('Movie.mkv',{exact:true}).waitFor();
  assert.strictEqual(await f.locator('[name=path]').inputValue(),'','Browsing is independent of the editable import path');
  assert(requests.some(r=>r.path==='/personal/browse'&&r.body.id==='fixture-1'&&r.body.path==='Movies/Drama'));
  await saved.getByRole('button',{name:'浏览目录'}).click();
  assert(await page.locator('#personal-browser').isHidden());

  // A delayed directory response must not repopulate the picker after a protocol switch.
  holdBrowse=true;
  const browseRequested=new Promise(resolve=>{notifyBrowse=resolve});
  await saved.getByRole('button',{name:'浏览目录'}).click();await browseRequested;
  const browseCancelled=page.waitForEvent('requestfailed',r=>new URL(r.url()).pathname==='/personal/browse');
  await page.locator('[data-personal-tab=SMB]').click();
  releaseBrowse();
  assert((await browseCancelled).failure().errorText.includes('ABORTED'),'module changes cancel the old request');
  await page.waitForTimeout(50);
  assert(await page.locator('#personal-browser').isHidden());
  assert.strictEqual(await page.locator('#personal-directories button').count(),0);
  await page.locator('[data-personal-tab=WebDAV]').click();

  await f.locator('[name=name]').fill('My HTTPS DAV');
  await f.locator('[name=address]').fill('https://nas.example/webdav');
  await f.locator('button[type=submit]').click();
  await page.locator('[data-connection=fixture-2]').waitFor({state:'visible'});
  assert(requests.some(r=>r.path==='/personal/save'&&r.body.address==='https://nas.example/webdav'));

  await page.locator('[data-personal-tab=SMB]').click();
  await f.locator('[name=name]').fill('My SMB');
  await f.locator('[name=address]').fill('192.168.1.15');
  await f.locator('[name=path]').fill('Movies');
  await f.locator('[name=username]').fill('smb-account');
  assert.strictEqual(await f.locator('[name=port]').inputValue(),'445');
  await f.locator('button[type=submit]').click();
  await page.locator('[data-connection=fixture-3]').waitFor({state:'visible'});
  assert(requests.some(r=>r.path==='/personal/save'&&r.body.protocol==='smb'&&r.body.host==='192.168.1.15'&&r.body.port===445));
  assert(!requests.some(r=>r.path==='/cloud'||r.path==='/cloud/test'));
  await page.locator('[data-personal-tab=SMB]').click();
  await f.locator('[name=name]').fill('Pending new connection');
  await f.locator('[name=address]').fill('192.168.1.15');
  await f.locator('[name=path]').fill('Movies');
  holdSave=true;
  const saveRequested=new Promise(resolve=>{notifySave=resolve});
  await f.locator('[name=username]').fill('submitted-account');
  await f.locator('button[type=submit]').click();await saveRequested;
  await f.locator('[name=name]').fill('New unsaved connection name');
  await f.locator('[name=username]').fill('new-account');
  releaseSave();
  await page.waitForFunction(()=>!document.querySelector('#personal-edit button[type=submit]').disabled);
  assert.strictEqual(await f.locator('[name=name]').inputValue(),'New unsaved connection name');
  assert.strictEqual(await f.locator('[name=username]').inputValue(),'new-account');
  assert.strictEqual(await f.locator('[name=id]').inputValue(),'','late save must not assign an ID to the edited new form');


  // A new form edited during an in-flight save keeps its edited password cleanly even if reusing the same text.
  holdSave=true;
  const repeatedSecretSave=new Promise(resolve=>{notifySave=resolve});
  await f.locator('[name=username]').fill('reused-account');
  await f.locator('[name=password]').fill('reused-secret');
  await f.locator('button[type=submit]').click();await repeatedSecretSave;
  await page.locator('[data-personal-tab=SMB]').click();
  await f.locator('[name=name]').fill('New form with reused account');
  await f.locator('[name=username]').fill('reused-account');
  await f.locator('[name=password]').fill('reused-secret');
  const repeatedSaveResponse=page.waitForResponse(r=>new URL(r.url()).pathname==='/personal/save');
  releaseSave();await repeatedSaveResponse;
  await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  assert.strictEqual(await f.locator('[name=username]').inputValue(),'reused-account');
  assert.strictEqual(await f.locator('[name=password]').inputValue(),'reused-secret');
  assert.strictEqual(await f.locator('[name=id]').inputValue(),'');

  await page.locator('[data-tab=sources]').click();
  await page.locator('#sources [name=url]').fill('http://饭太硬.net/tv');
  await page.locator('#sources button').click();
  await page.locator('#module-toast').waitFor({state:'visible'});
  assert.strictEqual(await page.locator('#module-toast').innerText(),'成功');
  assert(requests.some(r=>r.path==='/sources'&&r.body.url==='http://饭太硬.net/tv'));
  await page.locator('#sources [name=url]').fill('https://example.invalid/tv');
  sourceState='FAILED';
  await page.locator('#sources button').click();
  await page.waitForFunction(()=>document.querySelector('#module-toast').textContent==='失败');
  assert(requests.some(r=>r.path==='/sources'&&r.body.url==='https://example.invalid/tv'));

  sourceState='ACTIVE';holdSourceStatus=true;
  const statusRequested=new Promise(resolve=>{notifySourceStatus=resolve});
  await page.locator('#sources button').click();
  await statusRequested;
  await page.locator('[data-tab=live]').click();
  await page.locator('[data-tab=sources]').click();
  releaseSourceStatus();
  await page.waitForFunction(()=>!document.querySelector('#sources button').disabled);
  assert(await page.locator('#module-toast').isHidden(),'source result must not leak into live tab');
  // Switch between polling fetches, then submit again while the previous sleep is pending.
  sourceState='SAVED';
  const firstPending=page.waitForResponse(r=>new URL(r.url()).pathname==='/sources/status');
  await page.locator('#sources button').click();await firstPending;
  await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  await page.locator('[data-tab=live]').click();await page.locator('[data-tab=sources]').click();
  assert(await page.locator('#sources button').isEnabled(),'leaving a module releases its old UI owner');
  holdSourceStatus=true;
  const nextPoll=new Promise(resolve=>{notifySourceStatus=resolve});
  await page.locator('#sources button').click();await nextPoll;
  await page.waitForTimeout(1300);
  assert(await page.locator('#sources button').isDisabled(),'old finally cannot unlock the newer request');
  sourceState='ACTIVE';releaseSourceStatus();
  await page.waitForFunction(()=>!document.querySelector('#sources button').disabled);

  // Deterministic client deadline check only; this is not a network/performance measurement.
  await page.evaluate(()=>{window.__realDateNow=Date.now;window.__deadlineOffset=0;Date.now=()=>window.__realDateNow()+window.__deadlineOffset});
  sourceState='SAVED';
  await page.locator('#sources [name=url]').fill('https://example.invalid/deadline-fixture');
  const processing=page.waitForResponse(r=>new URL(r.url()).pathname==='/sources/status');
  await page.locator('#sources button').click();await processing;
  await page.evaluate(()=>{window.__deadlineOffset=51000});
  await page.waitForFunction(()=>document.querySelector('#module-toast').textContent==='仍在处理，请稍后查看');
  assert(await page.locator('#sources button').isEnabled());
  await page.evaluate(()=>{Date.now=window.__realDateNow;delete window.__realDateNow;delete window.__deadlineOffset});

  await page.locator('[data-tab=live]').click();
  await page.locator('#live [name=m3u]').fill('https://example.invalid/live.m3u');
  await page.locator('#live button').click();
  await page.waitForFunction(()=>document.querySelector('#module-toast').textContent==='成功'&&!document.querySelector('#module-toast').hidden);
  assert.strictEqual(requests.filter(r=>r.path==='/pair').length,1,'all modules share one pairing');
  assert(requests.filter(r=>r.path!=='/pair').every(r=>r.headers['x-herrin-session']==='mock-management'));
  assert(!requests.some(r=>r.path==='/tmdb/test'),'TMDB connectivity test endpoint must not be called');
  assert.deepStrictEqual(errors,[]);
  assert.equal(await page.locator('#personal-import').count(), 0, 'Add is the single save-and-import action');
  await page.screenshot({path:path.join(evidence,'phone-center-mobile.png'),fullPage:true});
  await page.locator('[data-tab=tmdb]').click();
  holdTmdb=true;
  const tmdbRequested=new Promise(resolve=>{notifyTmdb=resolve});
  await page.locator('#tmdb [name=token]').fill('late-token');
  await page.locator('#tmdb button[type=submit]').click();
  await tmdbRequested;
  await page.locator('#end').click();
  await page.locator('#manager').waitFor({state:'hidden'});
  assert.strictEqual(await page.locator('#module-toast').isHidden(),true,'ending the session clears notifications');
  releaseTmdb();
  await page.waitForFunction(()=>!document.querySelector('#tmdb button[type=submit]').disabled);
  assert(await page.locator('#module-toast').isHidden(),'ended-session response must not notify');
  assert.deepStrictEqual(errors,[],'failed end request must not reject an unhandled promise');
  fs.writeFileSync(path.join(evidence,'phone-center-result.json'),JSON.stringify({
   test:'Chromium mobile frontend with mocked API',source_sha:sourceSha,source_files_sha256:sourceHashes,passed:true,pairings:1,modules:4,requests:requests.length,
   imports:['http','https','smb'],sourceResults:['ACTIVE','FAILED','cancelled background ACTIVE','processing deadline is not failure'],requestOwnership:true,reusedPasswordIsolation:true,real_android_server:false,real_mobile_safari:false
  },null,2));
  console.log('PASS: mobile UI, HTTP/HTTPS + SMB forms, folders, scoped import feedback, session close (mock API only)');
 }finally{await browser.close()}
})().catch(e=>{console.error(e);process.exit(1)});
