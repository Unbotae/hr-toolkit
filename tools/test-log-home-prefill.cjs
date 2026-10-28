// Isolated package test using the persisted, project-associated Tomcat log source.
const fs = require('node:fs'), path = require('node:path'), crypto = require('node:crypto');
const { spawn } = require('node:child_process'), { createServer } = require('node:net');
const assert = require('node:assert/strict');
const { chromium } = require('C:/Users/10793/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright');
const root = path.resolve(__dirname, '..'), folder = path.join(root, '.codex-tmp', 'log-home-prefill-' + Date.now());
const options = Object.fromEntries(process.argv.slice(2).map(arg => { const i = arg.indexOf('='); return [arg.slice(2, i), arg.slice(i + 1)]; }));
const jar = path.resolve(options.jar || 'target/hr-toolkit-console.jar'), java = options.java || 'java';
fs.mkdirSync(folder, { recursive: true });
const bound = path.join(folder, 'config', 'application.yml'), embedded = path.join(folder, 'tomcat', 'webapps', 'longshine', 'WEB-INF', 'classes', 'application.yml');
const identity = options.identity === 'true', logs = identity ? path.join(folder, 'application-logs').replaceAll('\\', '/') : '/home/javaweb/logs';
if (identity) fs.mkdirSync(logs, { recursive: true });
fs.mkdirSync(path.dirname(bound), { recursive: true }); fs.mkdirSync(path.dirname(embedded), { recursive: true });
fs.writeFileSync(bound, 'spring.datasource.url: jdbc:dm://127.0.0.1:9/EXTERNAL\nspring.datasource.username: EXTERNAL\n');
fs.writeFileSync(embedded, `#Mybatis输出sql日志\nlogging:\n  home: '${logs}'\n  name: longshine\n  level:\n    com.beenflash.web.base.common.system.mapper: debug\n`);
const encode = value => Buffer.from(fs.realpathSync.native(value)).toString('base64url');
const password = crypto.randomBytes(20).toString('hex');
const configPath = path.join(folder, 'hr-toolkit.yml');
const config = { version: 1, instanceId: crypto.randomUUID(), login: { username: 'fixture', password }, initializationState: 'DRAFT', initialization: {
  applicationName: '隔离日志验证', middlewareType: 'TOMCAT', databaseType: 'DM', bindingVerified: true,
  applicationConfigPath: bound, applicationConfigFingerprint: crypto.createHash('sha256').update(fs.readFileSync(bound)).digest('hex'),
  logSourcePath: 'tomcat-additional:' + encode(bound) + ':' + encode(embedded) + ':logging.home',
  database: { id: 'database-1', type: 'DM', host: '127.0.0.1', port: 9, database: 'EXTERNAL', username: 'EXTERNAL' },
  modules: Object.fromEntries(['WORKSPACE','DATABASE','REDIS'].map(key => [key, { status: 'PASSED', message: '隔离夹具状态，非实际连接验证' }]))
} };
fs.writeFileSync(configPath, JSON.stringify(config));
const before = fs.readFileSync(configPath), errors = [], externalRequests = [];
let child, browser;
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
(async () => {
  const server = createServer(); await new Promise(resolve => server.listen(0, '127.0.0.1', resolve)); const port = server.address().port; await new Promise(resolve => server.close(resolve));
  const base = `http://127.0.0.1:${port}/hr-toolkit`;
  const fd = fs.openSync(path.join(folder, 'server.log'), 'a');
  child = spawn(java, ['-Xms64m','-Xmx256m','-jar',jar,'--host=127.0.0.1',`--port=${port}`,'--base-path=/hr-toolkit',`--config=${configPath}`,`--work-dir=${path.join(folder,'work')}`], { cwd: folder, windowsHide: true, stdio: ['ignore',fd,fd] }); fs.closeSync(fd);
  let healthy = false;
  for (let i=0;i<100;i++) { try { if ((await fetch(base+'/api/health')).ok) { healthy = true; break; } } catch {} await delay(200); }
  assert.ok(healthy);
  browser = await chromium.launch({ channel:'msedge',headless:true }); const context = await browser.newContext({ viewport:{width:1440,height:900} }), page = await context.newPage();
  page.on('pageerror', error => errors.push(error.message));
  page.on('request', request => { if (/^https?:/.test(request.url()) && !request.url().startsWith(base)) externalRequests.push(request.url()); });
  await page.goto(base+'/'); await page.getByLabel('用户名',{exact:true}).fill('fixture'); await page.getByLabel('密码',{exact:true}).fill(password); await page.getByRole('button',{name:'登录',exact:true}).click();
  await page.getByRole('heading',{name:'工作台内部目录',exact:true}).waitFor();
  for(let i=0;i<3;i++) await page.getByRole('button',{name:'下一步',exact:true}).click();
  await page.getByRole('heading',{name:'应用日志',exact:true}).waitFor();
  assert.equal(await page.getByLabel('应用日志目录',{exact:true}).inputValue(),logs);
  await page.screenshot({path:path.join(folder,'prefilled-1440x900.png')});
  assert.deepEqual(fs.readFileSync(configPath), before);
  if (identity) {
    const verify = async () => {
      const response = page.waitForResponse(r=>r.url().endsWith('/api/init/modules/LOGS/verify') && r.request().method()==='POST');
      await page.getByRole('button',{name:/^(开始验证|重新验证)$/}).click();
      const raw = await (await response).json();
      const value = raw.data || raw;
      assert.ok(value.modules, JSON.stringify(raw)); return value.modules.find(m=>m.key==='LOGS');
    };
    assert.equal((await verify()).status,'FAILED');
    await page.getByText(/目录可访问，未找到可读取的应用日志/).first().waitFor();
    await page.screenshot({path:path.join(folder,'empty-rejected-1440x900.png')});
    fs.mkdirSync(path.join(logs,'error')); fs.writeFileSync(path.join(logs,'error','other.error.log'),'unrelated');
    assert.equal((await verify()).status,'FAILED');
    fs.writeFileSync(path.join(logs,'error','longshine.error.2020-08-27.5.log'),'');
    const accepted = await verify(); assert.equal(accepted.status,'PASSED'); assert.match(accepted.message,/longshine.error.2020-08-27.5.log/);
    for (const [width,height] of [[1440,900],[1280,720],[1024,768]]) {
      await page.setViewportSize({width,height}); await page.screenshot({path:path.join(folder,`identified-${width}x${height}.png`)});
      assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false);
    }
  }
  assert.deepEqual(errors,[]); assert.deepEqual(externalRequests,[]);
  const result={jarSHA256:crypto.createHash('sha256').update(fs.readFileSync(jar)).digest('hex'),fixtureOnly:true,logDirectory:logs,realPackagedApiAndUi:true,prefillConfigurationUnchanged:true,identityScenarios:identity?['empty rejected','unrelated rejected','old archive accepted']:[],errors,externalRequests};
  fs.writeFileSync(path.join(folder,'result.json'),JSON.stringify(result,null,2)); console.log(JSON.stringify({folder,...result},null,2));
})().catch(error=>{console.error(error);console.error(folder);process.exitCode=1;}).finally(async()=>{if(browser)await browser.close();if(child&&child.exitCode===null){const done=new Promise(resolve=>child.once('exit',resolve));child.kill();await done;}});
