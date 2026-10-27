// Runs an isolated packaged-JAR/browser check; never uses a real HR configuration.
const fs = require('node:fs'), path = require('node:path'), crypto = require('node:crypto');
const {spawn} = require('node:child_process');
const assert = require('node:assert/strict');
const {createServer} = require('node:net');
const {createRequire} = require('node:module');
const {chromium} = createRequire(path.resolve(process.env.PLAYWRIGHT_ENTRY || 'node_modules/playwright/package.json'))('playwright');
const options = Object.fromEntries(process.argv.slice(2).map(arg => { const i=arg.indexOf('='); return [arg.slice(2,i),arg.slice(i+1)]; }));
const root = path.resolve(__dirname,'..'), jar=path.resolve(options.jar || path.join(root,'target/hr-toolkit-console.jar'));
const java=options.java || 'java', folder=path.join(root,'.codex-tmp','login-recovery-'+Date.now());
fs.mkdirSync(folder,{recursive:true});
const password='Before-'+crypto.randomBytes(16).toString('hex'), replacement='After-'+crypto.randomBytes(16).toString('hex');
const salt=crypto.randomBytes(16), secondary=crypto.randomBytes(16);
const hash=(value,s)=>crypto.pbkdf2Sync(value,s,120000,32,'sha256').toString('base64');
const config={version:1,instanceId:crypto.randomUUID(),login:{username:'reviewer',password},initializationState:'READY',initialization:{security:{securityQuestion:'本地验收城市',securityAnswerSalt:salt.toString('base64'),securityAnswerHash:hash('四川成都',salt),iterations:120000,secondaryPasswordSalt:secondary.toString('base64'),secondaryPasswordHash:hash('unused-secondary-fixture',secondary)}}};
const configPath=path.join(folder,'hr-toolkit.yml');fs.writeFileSync(configPath,JSON.stringify(config));
let processHandle,browser,port; const errors=[],external=[];
const delay=ms=>new Promise(resolve=>setTimeout(resolve,ms));
async function freePort(){const server=createServer();await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));const value=server.address().port;await new Promise(resolve=>server.close(resolve));return value;}
async function start(){
 const log=fs.openSync(path.join(folder,'server.log'),'a');
 processHandle=spawn(java,['-Xms64m','-Xmx256m','-jar',jar,'--host=127.0.0.1',`--port=${port}`,'--base-path=/hr-toolkit',`--config=${configPath}`,`--work-dir=${path.join(folder,'work')}`],{cwd:folder,windowsHide:true,stdio:['ignore',log,log]});fs.closeSync(log);
 for(let i=0;i<100;i++){if(processHandle.exitCode!==null)throw Error('Isolated server exited; inspect '+folder);try{if((await fetch(base+'/api/health')).ok)return;}catch{}await delay(200);}throw Error('Isolated server did not start');
}
async function stop(){if(!processHandle||processHandle.exitCode!==null)return;const stopped=new Promise(resolve=>processHandle.once('exit',resolve));processHandle.kill();await stopped;}
let base;
(async()=>{
 port=await freePort();base=`http://127.0.0.1:${port}/hr-toolkit`;await start();browser=await chromium.launch({headless:true,channel:'msedge'});
 const oldContext=await browser.newContext();let response=await oldContext.request.post(base+'/api/auth/login',{data:{username:'reviewer',password}});assert.equal(response.status(),200);
 const context=await browser.newContext(),page=await context.newPage();page.on('pageerror',e=>errors.push(String(e)));page.on('request',request=>{if(/^https?:/.test(request.url())&&!request.url().startsWith(base))external.push(request.url());});
 for(const [width,height] of [[1440,900],[1280,720],[1024,768],[390,844]]){
  await page.setViewportSize({width,height});await page.goto(base+'/');await page.getByRole('heading',{name:'登录工作台'}).waitFor();await page.evaluate(()=>document.fonts.ready);
  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));await page.screenshot({path:path.join(folder,`login-${width}.png`),fullPage:true});
 }
 await page.setViewportSize({width:1440,height:900});
 await page.getByRole('button',{name:'忘记密码',exact:true}).click();await page.getByLabel('用户名',{exact:true}).fill('reviewer');await page.getByRole('button',{name:'下一步',exact:true}).click();
 await page.getByText('本地验收城市',{exact:true}).waitFor();await page.getByLabel('安全问题答案',{exact:true}).fill('错误答案');await page.getByRole('button',{name:'验证答案',exact:true}).click();await page.getByRole('alert').filter({hasText:'答案错误'}).waitFor();
 await page.screenshot({path:path.join(folder,'recovery-wrong-answer.png')});
 await page.getByLabel('安全问题答案',{exact:true}).fill('四川成都');await page.getByRole('button',{name:'验证答案',exact:true}).click();await page.getByRole('heading',{name:'设置新密码'}).waitFor();
 await page.getByLabel('新密码',{exact:true}).fill(replacement);await page.getByLabel('确认新密码',{exact:true}).fill('different');await page.getByRole('button',{name:'重置密码',exact:true}).click();await page.getByRole('alert').filter({hasText:'不一致'}).waitFor();await page.screenshot({path:path.join(folder,'recovery-mismatch.png')});
 await page.getByLabel('确认新密码',{exact:true}).fill(replacement);await page.getByRole('button',{name:'重置密码',exact:true}).click();await page.getByRole('status').filter({hasText:'密码已重置'}).waitFor();
 assert.equal((await (await oldContext.request.get(base+'/api/bootstrap')).json()).authenticated,false);
 assert.equal((await context.request.post(base+'/api/auth/login',{data:{username:'reviewer',password}})).status(),401);
 await page.getByLabel('用户名',{exact:true}).fill('reviewer');await page.getByLabel('密码',{exact:true}).fill(replacement);await page.getByRole('button',{name:'登录',exact:true}).click();await page.getByRole('heading',{name:'资源使用',exact:true}).waitFor();
 await stop();await start();
 response=await context.request.post(base+'/api/auth/login',{data:{username:'reviewer',password:replacement}});assert.equal(response.status(),200);
 const text=fs.readFileSync(configPath,'utf8');assert.ok(!text.includes(password));
 assert.deepEqual(errors,[]);assert.deepEqual(external,[]);
 fs.writeFileSync(path.join(folder,'result.json'),JSON.stringify({passed:true,packagedJar:jar,java,viewportCount:4,checks:['real security question','wrong answer rejected','Chinese answer verified','mismatch rejected','real password reset','old sessions invalidated','old password rejected','new password UI login','restart retains new password','offline browser assets'],errors,external},null,2));
 console.log('PASS evidence='+folder);
})().catch(error=>{console.error(error);console.error('Evidence:',folder);process.exitCode=1;}).finally(async()=>{if(browser)await browser.close();await stop();});
