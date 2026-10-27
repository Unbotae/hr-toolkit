// Isolated Java8/JAR browser verification. Never connects to an HR environment.
const fs = require('node:fs'), path = require('node:path'), crypto = require('node:crypto');
const { spawn } = require('node:child_process'), { createServer } = require('node:net');
const assert = require('node:assert/strict');
const { chromium } = require('C:/Users/10793/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright');
const root = path.resolve(__dirname, '..');
const options = Object.fromEntries(process.argv.slice(2).map(arg => { const index = arg.indexOf('='); return [arg.slice(2, index), arg.slice(index + 1)]; }));
const jar = path.resolve(options.jar || path.join(root, 'target/hr-toolkit-console.jar'));
const java = options.java || 'java';
const folder = path.join(root, '.codex-tmp', 'initialization-experience-' + Date.now());
fs.mkdirSync(folder, { recursive: true });
const posix = value => value.replaceAll('\\', '/');
const logs = path.join(folder, 'application-logs'), alternateLogs = path.join(folder, 'manual-logs'), frontend = path.join(folder, 'frontend');
for (const directory of [logs, alternateLogs, frontend]) fs.mkdirSync(directory);
fs.writeFileSync(path.join(frontend, 'index.html'), '<!doctype html><title>Isolated fixture</title>');
const configFile = path.join(folder, 'fixture-application.yml');
fs.writeFileSync(configFile, JSON.stringify({ app: { data: posix(folder) },
  spring: { datasource: { url: 'jdbc:dm://127.0.0.1:9/ISOLATED_UI_TEST', username: 'ISOLATED_UI_TEST', password: 'not-a-real-database' }, redis: { host: '127.0.0.1', port: 9, database: 0, password: 'not-a-real-redis' } },
  logging: { home: '${app.data}/application-logs' },
}));
const secondary = 'UI-' + crypto.randomBytes(16).toString('hex');
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
let child, browser, base;
const pageErrors = [], external = [], screenshots = [], outcomes = [];
async function freePort() { const server = createServer(); await new Promise(resolve => server.listen(0, '127.0.0.1', resolve)); const port = server.address().port; await new Promise(resolve => server.close(resolve)); return port; }
async function start() {
  const fd = fs.openSync(path.join(folder, 'server.log'), 'a');
  child = spawn(java, ['-Xms64m', '-Xmx256m', '-jar', jar, '--host=127.0.0.1', '--port=' + new URL(base).port, '--base-path=/hr-toolkit', '--config=' + path.join(folder, 'hr-toolkit.yml'), '--work-dir=' + path.join(folder, 'work')], { cwd: folder, windowsHide: true, stdio: ['ignore', fd, fd] });
  fs.closeSync(fd);
  for (let attempt = 0; attempt < 100; attempt++) { if (child.exitCode !== null) throw Error('Server exited'); try { if ((await fetch(base + '/api/health')).ok) return; } catch {} await delay(250); }
  throw Error('Server startup timed out');
}
async function stop() { if (!child || child.exitCode !== null) return; const exit = new Promise(resolve => child.once('exit', resolve)); child.kill(); await exit; }
async function main() {
  base = `http://127.0.0.1:${await freePort()}/hr-toolkit`;
  await start(); browser = await chromium.launch({ headless: true, channel: 'msedge' });
  const context = await browser.newContext(), page = await context.newPage();
  page.setDefaultTimeout(15000);
  page.on('pageerror', error => pageErrors.push(error.message));
  page.on('request', request => { if (/^https?:/.test(request.url()) && !request.url().startsWith(base)) external.push(request.url()); });
  async function checkLayout(name, sizes = [[1440,900],[1280,720],[1024,768],[390,844]]) {
    for (const [width, height] of sizes) {
      await page.setViewportSize({ width, height }); await page.evaluate(() => document.fonts.ready);
      await page.locator('img').evaluateAll(images => Promise.all(images.map(img => img.decode())));
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false, name + ' horizontal overflow');
      const footer = await page.locator('.initialization-footer').boundingBox();
      assert.ok(footer && footer.y >= 0 && footer.y + footer.height <= height + 1, name + ' footer outside viewport');
      const image = `${name}-${width}x${height}.png`; await page.screenshot({ path: path.join(folder, image), fullPage: true }); screenshots.push(image);
    }
    await page.setViewportSize({ width: 1440, height: 900 });
  }
  async function currentDraft() { const response = await context.request.get(base + '/api/init/draft'); assert.equal(response.status(), 200); return response.json(); }
  async function verify(key) {
    const request = page.waitForResponse(response => response.url().endsWith(`/modules/${key}/verify`));
    await page.getByRole('button', { name: /^(开始验证|重新验证)$/ }).click();
    const response = await request; assert.equal(response.status(), 200);
    const view = await response.json(), module = view.modules.find(item => item.key === key);
    outcomes.push({ key, status: module.status });
    await page.getByRole('button', { name: /^(开始验证|重新验证)$/ }).waitFor({ state: 'visible' });
    return module.status;
  }
  async function advance(status) {
    const button = status === 'FAILED' ? '跳过该模块，下一步' : '下一步';
    await page.getByRole('button', { name: button, exact: true }).click();
  }
  await page.goto(base + '/');
  await page.getByLabel('用户名', { exact: true }).fill('admin'); await page.getByLabel('密码', { exact: true }).fill('admin');
  await page.getByRole('button', { name: '登录', exact: true }).click();
  await page.getByRole('heading', { name: '绑定应用', exact: true }).waitFor();
  await checkLayout('binding');
  assert.equal(await page.getByLabel('系统配置文件application.yml路径', { exact: true }).inputValue(), '');
  await page.getByLabel('系统配置文件application.yml路径', { exact: true }).fill(posix(configFile));
  await page.getByRole('button', { name: 'Tomcat', exact: true }).click();
  await page.getByRole('button', { name: '绑定应用', exact: true }).click();
  await page.getByRole('heading', { name: '工作台内部目录', exact: true }).waitFor();
  await page.getByRole('button', { name: '下一步', exact: true }).click();
  await page.getByRole('alert').filter({ hasText: '请先验证' }).waitFor();
  assert.equal(await verify('WORKSPACE'), 'PASSED');
  await page.getByRole('heading', { name: '工作台内部目录', exact: true }).waitFor();
  await checkLayout('workspace'); await advance('PASSED');
  assert.equal(await verify('DATABASE'), 'FAILED'); await advance('FAILED');
  assert.equal(await verify('REDIS'), 'FAILED'); await advance('FAILED');
  await page.getByRole('heading', { name: '应用日志', exact: true }).waitFor();
  assert.equal(await page.getByLabel('应用日志目录', { exact: true }).inputValue(), posix(logs));
  await page.getByLabel('应用日志目录', { exact: true }).fill(posix(alternateLogs));
  assert.equal(await verify('LOGS'), 'PASSED'); await advance('PASSED');
  await page.getByLabel('Tomcat安装目录', { exact: true }).fill(posix(path.join(folder, 'missing-tomcat')));
  assert.equal(await verify('MIDDLEWARE'), 'FAILED'); await advance('FAILED');
  await page.getByLabel('前端部署目录', { exact: true }).fill(posix(frontend));
  assert.equal(await verify('FRONTEND'), 'PASSED'); await advance('PASSED');
  await advance(await verify('WAR'));
  await advance(await verify('INTERFACE'));
  await advance(await verify('INJECTION'));
  await advance(await verify('FILES'));
  await advance(await verify('TERMINAL'));
  await page.getByRole('heading', { name: '数据库备份环境', exact: true }).waitFor();
  await page.getByLabel('数据库服务器SSH端口', { exact: true }).fill('9');
  await page.getByLabel('数据库服务器系统用户名', { exact: true }).fill('isolated-fixture');
  await page.getByLabel('数据库服务器系统用户密码', { exact: true }).fill('not-a-real-server-password');
  await page.getByLabel('数据库服务器DM安装目录', { exact: true }).fill('/home/dmdba/dmdbms');
  assert.equal(await page.getByLabel('数据库服务器备份暂存目录', { exact: true }).inputValue(), '/home/dmdba/hr-toolkit/backups');
  await page.getByLabel('数据库服务器DM安装目录', { exact: true }).focus();
  await page.getByRole('complementary', { name: '填写说明' }).getByRole('heading', { name: 'DM安装目录' }).waitFor();
  assert.equal(await verify('BACKUP'), 'FAILED');
  await checkLayout('backup-failure');
  await page.getByRole('button', { name: '收起填写说明', exact: true }).click();
  assert.equal(await page.getByRole('complementary', { name: '填写说明' }).count(), 0);
  await page.getByRole('button', { name: '展开填写说明', exact: true }).click();
  await advance('FAILED');
  await page.getByRole('heading', { name: '验证摘要', exact: true }).waitFor();
  await checkLayout('summary');
  await page.getByLabel('二级密码', { exact: true }).fill(secondary); await page.getByLabel('确认二级密码', { exact: true }).fill(secondary);
  await page.getByLabel('安全问题', { exact: true }).fill('隔离验收城市'); await page.getByLabel('安全问题答案', { exact: true }).fill('四川成都');
  await page.getByRole('button', { name: '完成初始化', exact: true }).click();
  await page.getByRole('alert').filter({ hasText: '请确认' }).waitFor();
  await page.getByRole('checkbox', { name: /我确认未通过/ }).check();
  await page.getByRole('button', { name: '完成初始化', exact: true }).click();
  await page.getByRole('heading', { name: '资源使用', exact: true }).waitFor();
  const saved = await currentDraft(); assert.equal(saved.state, 'READY'); assert.equal(posix(saved.applicationConfig.logDirectory), posix(alternateLogs));
  await page.getByRole('button', { name: '二级功能未解锁', exact: true }).click();
  await page.getByLabel('二级密码', { exact: true }).fill(secondary); await page.getByRole('button', { name: '解锁运维操作', exact: true }).click();
  await page.getByRole('button', { name: '二级功能已解锁，点击锁定', exact: true }).waitFor();
  await page.getByRole('button', { name: '打开设置', exact: true }).click();
  await page.getByRole('heading', { name: '工作台内部目录', exact: true }).waitFor();
  await page.getByRole('button', { name: /^4 应用日志/ }).click();
  assert.equal(posix(await page.getByLabel('应用日志目录', { exact: true }).inputValue()), posix(alternateLogs));
  await page.getByLabel('应用日志目录', { exact: true }).fill(posix(logs));
  assert.equal(await verify('LOGS'), 'PASSED');
  // All other recorded failures remain failures and still require explicit acceptance.
  await page.getByRole('button', { name: '验证摘要', exact: true }).click();
  await page.getByRole('checkbox', { name: /我确认未通过/ }).check();
  await page.getByRole('button', { name: '保存验证结果', exact: true }).click();
  await page.getByRole('heading', { name: '工作台内部目录', exact: true }).waitFor();
  const embedded = page.locator('.initialization-page--embedded');
  assert.equal(await embedded.evaluate(element => getComputedStyle(element).display), 'grid', 'Settings must preserve the embedded grid, not legacy block layout');
  const sidebar = await embedded.locator('.init-sidebar').boundingBox(), content = await embedded.locator('.setup-content').boundingBox();
  assert.ok(sidebar.width <= 260 && content.x >= sidebar.x + sidebar.width - 1, 'Settings sidebar must sit beside the form');
  await page.screenshot({ path: path.join(folder, 'settings-1440x900.png'), fullPage: true }); screenshots.push('settings-1440x900.png');
  assert.equal(posix((await currentDraft()).applicationConfig.logDirectory), posix(logs));
  assert.deepEqual(pageErrors, []); assert.deepEqual(external, []);
  fs.writeFileSync(path.join(folder, 'result.json'), JSON.stringify({ jarSHA256: crypto.createHash('sha256').update(fs.readFileSync(jar)).digest('hex'), java, fixtureOnly: true, initializationCompleted: true, settingsRevalidationCompleted: true, logPathDetected: true, manualLogOverrideRestored: true, chineseAnswerAccepted: true, noImplicitAdvance: true, outcomes, screenshots, pageErrors, externalRequests: external }, null, 2));
  console.log(JSON.stringify({ folder, outcomes, screenshots: screenshots.length, initialized: true, settingsRevalidated: true, pageErrors, externalRequests: external }, null, 2));
}
main().catch(error => { console.error(error); console.error('Evidence directory: ' + folder); process.exitCode = 1; }).finally(async () => { if (browser) await browser.close(); await stop(); });
