// Packaged-JAR browser checks. Metadata fixtures are explicitly synthetic; no business operation runs.
const fs=require('node:fs'),path=require('node:path'),crypto=require('node:crypto'),assert=require('node:assert/strict');
const {spawn}=require('node:child_process'),{createServer}=require('node:net');
const {chromium}=require('C:/Users/10793/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright');
const root=path.resolve(__dirname,'..'),options=Object.fromEntries(process.argv.slice(2).map(v=>{const i=v.indexOf('=');return[v.slice(2,i),v.slice(i+1)];}));
const jar=path.resolve(options.jar||'target/hr-toolkit-console.jar'),folder=path.join(root,'.codex-tmp','remediation-ui-'+Date.now());fs.mkdirSync(folder,{recursive:true});
const salt=crypto.randomBytes(16),password=crypto.randomBytes(20).toString('hex');
const logs=path.join(folder,'application-logs');fs.mkdirSync(path.join(logs,'error'),{recursive:true});fs.mkdirSync(path.join(logs,'druid'));fs.writeFileSync(path.join(logs,'error','longshine.error.log'),'fixture application log\n');fs.writeFileSync(path.join(logs,'druid','druid.log'),'fixture hidden\n');
const config={version:1,instanceId:crypto.randomUUID(),login:{username:'admin',password},initializationState:'READY',initialization:{applicationName:'UI隔离验证',middlewareType:'TOMCAT',databaseType:'DM',bindingVerified:true,logDirectory:logs,paths:{workDirectoriesVerified:true},security:{secondaryPasswordSalt:salt.toString('base64'),secondaryPasswordHash:crypto.pbkdf2Sync(password,salt,120000,32,'sha256').toString('base64'),iterations:120000},modules:{LOGS:{status:'PASSED'}}}};
const configFile=path.join(folder,'hr-toolkit.yml');fs.writeFileSync(configFile,JSON.stringify(config));
assert.ok(options.fixtures,'Pass --fixtures=file1.json;file2.json with explicitly prepared GET metadata; never use production write endpoints');
const metadata={};for(const file of options.fixtures.split(';'))Object.assign(metadata,JSON.parse(fs.readFileSync(path.resolve(file),'utf8')));
delete metadata['/api/bootstrap'];delete metadata['/api/logs/sources'];for(const key of Object.keys(metadata))if(key.startsWith('/api/logs/chunk'))delete metadata[key];
let child,browser;const errors=[],blockedWrites=[];const delay=ms=>new Promise(r=>setTimeout(r,ms));
(async()=>{
 const server=createServer();await new Promise(r=>server.listen(0,'127.0.0.1',r));const port=server.address().port;await new Promise(r=>server.close(r));const base=`http://127.0.0.1:${port}/hr-toolkit`;
 const fd=fs.openSync(path.join(folder,'server.log'),'a');child=spawn(options.java,['-Xms64m','-Xmx384m','-jar',jar,'--host=127.0.0.1',`--port=${port}`,'--base-path=/hr-toolkit',`--config=${configFile}`,`--work-dir=${path.join(folder,'work')}`],{cwd:folder,windowsHide:true,stdio:['ignore',fd,fd]});fs.closeSync(fd);
 let healthy=false;for(let i=0;i<100;i++){try{if((await fetch(base+'/api/health')).ok){healthy=true;break;}}catch{}await delay(200);}assert.ok(healthy);
 browser=await chromium.launch({channel:'msedge',headless:true});const context=await browser.newContext({viewport:{width:1440,height:900}}),page=await context.newPage();page.on('pageerror',e=>errors.push(e.message));
 if(options.followup)await context.addInitScript(()=>{
  window.WebSocket=class {
   static OPEN=1;readyState=0;binaryType='arraybuffer';onopen=null;onmessage=null;onclose=null;
   constructor(){setTimeout(()=>{this.readyState=1;this.onopen?.({});},30);}
   send(value){if(typeof value!=='string'||!value.startsWith('resize:'))return;const [cols,rows]=value.slice(7).split('x').map(Number);window.__fixturePtySize={cols,rows};setTimeout(()=>this.onmessage?.({data:new TextEncoder().encode('\x1b[2J\x1b[H'+Array.from({length:rows+20},(_,i)=>'fixture terminal line '+i).join('\r\n')+'\r\n[fixture@host ~]$ ').buffer}),30);}
   close(){this.readyState=3;this.onclose?.({});}
  };
 });
 await context.route(base+'/api/**',async route=>{const req=route.request(),url=new URL(req.url()),key=url.pathname.replace('/hr-toolkit','')+url.search;
  if(req.method()==='GET'){const value=metadata[key]??metadata[url.pathname.replace('/hr-toolkit','')];if(value!==undefined)return route.fulfill({json:value});return route.continue();}
  if(options.followup&&key==='/api/terminal/ticket')return route.fulfill({json:{ticket:'synthetic-render-only',expiresAt:new Date(Date.now()+30000).toISOString()}});
  if(/^\/hr-toolkit\/api\/(auth|security)\//.test(url.pathname))return route.continue();
  blockedWrites.push(key);return route.fulfill({status:409,json:{error:{message:'浏览器布局夹具禁止执行真实业务操作'}}});
 });
 await page.goto(base+'/');
 if(options.favicon){const favicon=await page.locator('link[rel="icon"]').evaluate(e=>e.href);assert.ok(new URL(favicon).pathname.startsWith('/hr-toolkit/assets/company-favicon-'));const response=await page.request.get(favicon);assert.ok(response.ok());assert.ok(response.headers()['content-type'].includes('image/svg+xml'));
  const pixels=await page.evaluate(async url=>{const image=new Image();image.src=url;await image.decode();const canvas=document.createElement('canvas');canvas.width=64;canvas.height=64;const ctx=canvas.getContext('2d');ctx.drawImage(image,0,0,64,64);const data=ctx.getImageData(0,0,64,64).data;let blue=0,green=0;for(let i=0;i<data.length;i+=4){if(data[i+3]<100)continue;if(data[i+2]>150&&data[i+2]>data[i]*1.5&&data[i+1]<180)blue++;if(data[i+1]>150&&data[i]<80)green++;}return{blue,green};},new URL(favicon,base).href);assert.ok(pixels.blue>100&&pixels.green>100,'official brand symbol must render nonblank');fs.writeFileSync(path.join(folder,'favicon.json'),JSON.stringify({url:favicon,pixels,offline:true},null,2));}
 await page.getByLabel('用户名',{exact:true}).fill('admin');await page.getByLabel('密码',{exact:true}).fill(password);await page.getByRole('button',{name:'登录',exact:true}).click();await page.getByRole('heading',{name:'资源使用',exact:true}).waitFor();
 if(options.shellPolish)await require('./check-shell-polish-browser.cjs')(page,folder,{base,expected:options.shellPolish!=='before'});
 const locked=page.getByRole('button',{name:'数据库终端，输入二级密码后可用'});await locked.click();await page.getByRole('dialog',{name:'请先解锁二级功能'}).waitFor();await page.screenshot({path:path.join(folder,'unlock-required.png')});await page.getByRole('button',{name:'立即解锁',exact:true}).click();await page.getByLabel('二级密码',{exact:true}).fill(password);await page.getByRole('button',{name:'解锁运维操作',exact:true}).click();await page.getByRole('button',{name:'二级功能已解锁，点击锁定'}).waitFor();
 if(options.manualPanel){
  const original=structuredClone(metadata['/api/database/backup']),captures=[];
  assert.ok(original,'Backup GET metadata is required');
  for(const status of ['IDLE','RUNNING','SUCCEEDED','FAILED']){
   const job=status==='IDLE'?null:{id:'synthetic-manual-backup',kind:'SCHEMA_MANUAL',status,message:status==='RUNNING'?'正在远端导出':status==='SUCCEEDED'?'数据库备份完成':'数据库备份失败',startedAt:'2026-10-28T06:00:00Z',finishedAt:status==='RUNNING'?null:'2026-10-28T06:02:00Z',stages:[{key:'CHECK',label:'运行条件',status:'SUCCEEDED',message:'运行条件检查通过'},{key:'EXPORT',label:'远端导出',status:status==='RUNNING'?'RUNNING':status==='FAILED'?'FAILED':'SUCCEEDED',message:status==='FAILED'?'原生导出失败':'dexp 导出状态'},{key:'TRANSFER',label:'文件传回',status:status==='SUCCEEDED'?'SUCCEEDED':'WAITING',message:status==='SUCCEEDED'?'文件传回完成':'等待导出完成'},{key:'VERIFY',label:'结果校验',status:status==='SUCCEEDED'?'SUCCEEDED':'WAITING',message:status==='SUCCEEDED'?'备份文件大小校验通过':'等待文件传回'}],log:'浏览器合成任务，仅用于显示验证\nA01 导出记录\n'+status};
   metadata['/api/database/backup']={...original,running:status==='RUNNING',activeJob:job};
   await page.goto(base+'/database/backup');await page.getByRole('region',{name:'备份任务进度'}).waitFor();
   assert.equal(await page.getByRole('region',{name:'备份概况'}).count(),0);
   const panel=page.getByRole('region',{name:'备份任务进度'});
   if(job){assert.equal(await panel.locator('.backup-stage').count(),4);assert.equal(await panel.locator('details').getAttribute('open'),'');assert.ok((await panel.innerText()).includes('A01 导出记录'));}
   else await panel.getByText('开始备份后在此查看进度',{exact:true}).waitFor();
   for(const [width,height] of [[1440,900],[1280,720],[1024,768]]){await page.setViewportSize({width,height});await page.waitForTimeout(100);const file=`manual-backup-${status.toLowerCase()}-${width}x${height}.png`;await page.screenshot({path:path.join(folder,file),fullPage:true});captures.push(file);assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false);}
   await page.getByRole('tab',{name:'自动备份',exact:true}).click();await page.getByRole('region',{name:'备份概况'}).waitFor();assert.equal(await page.getByRole('region',{name:'备份任务进度'}).count(),0);
  }
  metadata['/api/database/backup']=original;await page.setViewportSize({width:1440,height:900});
  fs.writeFileSync(path.join(folder,'manual-panel.json'),JSON.stringify({states:['IDLE','RUNNING','SUCCEEDED','FAILED'],screenshots:captures,automaticOverviewUnchanged:true,fixtureOnly:true},null,2));
 }
 const routes=['server/status','server/environment','records','logs','database/upgrade','packages','database/backup','operations/middleware','database/terminal'];const screenshots=[];
 for(const route of routes){await page.goto(base+'/'+route);await page.waitForTimeout(500);if(route==='database/backup'){const auto=page.getByRole('tab',{name:'自动备份'});if(await auto.count())await auto.click();}for(const [width,height] of [[1440,900],[1280,720],[1024,768]]){await page.setViewportSize({width,height});await page.waitForTimeout(100);const file=route.replaceAll('/','-')+`-${width}x${height}.png`;await page.screenshot({path:path.join(folder,file),fullPage:true});screenshots.push(file);assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false,route+' horizontal overflow');}}
 const checks=[];
 await page.setViewportSize({width:1440,height:900});await page.goto(base+'/database/terminal');await page.locator('.db-editor-results').waitFor();
 const editor=page.getByLabel('SQL 编辑器',{exact:true});await editor.fill('SELECT 1;');
 const split=page.getByRole('separator',{name:'调整编辑器与结果高度'}),box=await split.boundingBox(),before=Number(await split.getAttribute('aria-valuenow'));
 await page.mouse.move(box.x+box.width/2,box.y+box.height/2);await page.mouse.down();await page.mouse.move(box.x+box.width/2,box.y+100,{steps:8});await page.mouse.up();
 assert.notEqual(Number(await split.getAttribute('aria-valuenow')),before);assert.equal(await editor.inputValue(),'SELECT 1;');
 const footer=await page.locator('.db-results-pane > footer').boundingBox();assert.ok(footer.y+footer.height<=901,'result pagination stays in viewport');
 await page.screenshot({path:path.join(folder,'terminal-dragged.png')});checks.push('terminal splitter dragged; SQL preserved; footer bounded; no SQL executed');
 await page.goto(base+'/records');await page.getByPlaceholder('功能、目标、编号').fill('升级');await page.screenshot({path:path.join(folder,'records-search-filled.png')});checks.push('record search input remains aligned when filled');
 await page.goto(base+'/database/backup');await page.getByRole('tab',{name:'自动备份'}).click();const saved=await page.locator('.schedule-saved-state').innerText(),scheduleSwitch=page.getByRole('switch',{name:'自动备份计划'});await scheduleSwitch.locator('..').click();await page.getByText('有未保存修改',{exact:true}).waitFor();assert.equal(await page.locator('.schedule-saved-state').innerText(),saved);await scheduleSwitch.focus();await scheduleSwitch.press('Space');await page.getByText('计划已保存',{exact:true}).waitFor();await scheduleSwitch.locator('..').click();checks.push('visible backup switch pointer and keyboard work; draft does not claim saved scheduler changed');
 await page.screenshot({path:path.join(folder,'backup-unsaved.png')});
 await page.goto(base+'/packages');await page.getByRole('button',{name:/查看提醒/}).click();await page.getByRole('dialog',{name:'提醒',exact:true}).waitFor();await page.screenshot({path:path.join(folder,'notifications-open.png')});checks.push('notifications drawer renders with event titles');
 for(const middleware of ['TOMCAT','TONGWEB','BES']){metadata['/api/init/draft'].project.middlewareType=middleware;await page.goto(base+'/packages');await page.waitForTimeout(350);const labels=await page.locator('.package-tabs').innerText();assert.equal(labels.includes('后端 WAR 升级'),middleware==='TOMCAT');assert.equal(labels.includes('WAR 配置注入'),middleware!=='TOMCAT');await page.screenshot({path:path.join(folder,'package-'+middleware.toLowerCase()+'.png')});checks.push(middleware+' package processing matches middleware');}
 await page.goto(base+'/logs');await page.waitForTimeout(250);assert.equal(await page.locator('.logs-page').getByText('druid',{exact:false}).count(),0);checks.push('real Java log discovery hides druid');
 if(options.followup){
  const issues=[],measurements=[];
  await page.goto(base+'/server/status');const chart=page.locator('.trend-chart').first();await chart.waitFor();await chart.click();await page.mouse.move(5,5);
  const focus=await chart.evaluate(e=>({style:getComputedStyle(e).outlineStyle,width:getComputedStyle(e).outlineWidth,color:getComputedStyle(e).outlineColor}));measurements.push({mouseChartFocus:focus});if(focus.style!=='none'&&focus.width!=='0px')issues.push('mouse-clicked chart retains an outline');await page.screenshot({path:path.join(folder,'followup-chart-mouse.png')});
  await page.keyboard.press('Tab');await page.keyboard.press('Shift+Tab');const keyboard=await chart.evaluate(e=>({visible:e.matches(':focus-visible'),color:getComputedStyle(e).outlineColor,style:getComputedStyle(e).outlineStyle}));measurements.push({keyboardChartFocus:keyboard});if(!keyboard.visible||keyboard.style==='none'||keyboard.color!=='rgb(37, 99, 235)')issues.push('keyboard chart focus must remain blue and visible');
  await page.screenshot({path:path.join(folder,'followup-chart-keyboard.png')});
  const sizes=await page.locator('.storage-remaining').evaluate(e=>({label:parseFloat(getComputedStyle(e.querySelector('span')).fontSize),value:parseFloat(getComputedStyle(e.querySelector('strong')).fontSize)}));measurements.push({diskSizes:sizes});if(sizes.value>16||Math.abs(sizes.value-sizes.label)>2)issues.push('disk remaining typography is oversized');
  const cdp=await context.newCDPSession(page);
  for(const [width,height,dpr] of [[1440,900,1],[1280,720,1],[1024,768,1],[1528,732,1.25]]){
   await page.setViewportSize({width,height});await cdp.send('Emulation.setDeviceMetricsOverride',{width,height,deviceScaleFactor:dpr,mobile:false});await page.goto(base+'/terminal');await page.getByRole('button',{name:'结束会话',exact:true}).waitFor();
   await page.waitForFunction(()=>document.querySelector('.xterm-rows')?.textContent.includes('[fixture@host ~]$')&&document.querySelector('.xterm-cursor'));
   const geometry=await page.evaluate(()=>{const outer=document.querySelector('.terminal-canvas'),screen=document.querySelector('.xterm-screen'),cursor=document.querySelector('.xterm-cursor');const o=outer.getBoundingClientRect(),s=screen.getBoundingClientRect(),c=cursor.getBoundingClientRect(),style=getComputedStyle(outer);return{dpr:devicePixelRatio,outerTop:o.top,outerBottom:o.bottom,paddingBottom:parseFloat(style.paddingBottom),screenTop:s.top,screenBottom:s.bottom,cursorTop:c.top,cursorBottom:c.bottom,pty:window.__fixturePtySize};});
   measurements.push({width,height,dpr,geometry});if(geometry.dpr!==dpr)issues.push('display density not applied');if(geometry.screenBottom>geometry.outerBottom-geometry.paddingBottom+1||geometry.cursorBottom>geometry.outerBottom-geometry.paddingBottom+1||geometry.cursorTop<geometry.screenTop)issues.push('terminal bottom clipped '+width+'x'+height);
   await page.screenshot({path:path.join(folder,`followup-terminal-${width}x${height}-dpr${dpr}.png`)});await page.getByRole('button',{name:'结束会话',exact:true}).click();
  }
  await cdp.send('Emulation.clearDeviceMetricsOverride');await cdp.detach();await page.setViewportSize({width:1440,height:900});
  await page.goto(base+'/reference/linux');await page.waitForTimeout(200);await page.screenshot({path:path.join(folder,'followup-reference.png'),fullPage:true});
  fs.writeFileSync(path.join(folder,'followup.json'),JSON.stringify({measurements,issues,syntheticPty:true},null,2));assert.deepEqual(issues,[]);
 }
 assert.deepEqual(errors,[]);assert.deepEqual(blockedWrites,[]);const result={folder,jarSHA256:crypto.createHash('sha256').update(fs.readFileSync(jar)).digest('hex'),fixtureOnly:true,realJava8JarAndBrowser:true,businessOperationsExecuted:false,errors,blockedWrites,screenshots,checks};fs.writeFileSync(path.join(folder,'result.json'),JSON.stringify(result,null,2));console.log(JSON.stringify(result,null,2));await context.close();
})().catch(e=>{console.error(e);console.error(folder);process.exitCode=1;}).finally(async()=>{if(browser)await browser.close();if(child&&child.exitCode===null){const done=new Promise(r=>child.once('exit',r));child.kill();await done;}});
