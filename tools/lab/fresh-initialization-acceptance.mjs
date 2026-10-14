import fs from 'node:fs/promises';
import crypto from 'node:crypto';

const base = 'http://127.0.0.1:18196/hr-toolkit/';
const root = '/home/appuser/hr-toolkit-fresh-20261015';
const out = `E:/hr-toolkit-lab/results-20261015/fresh-initialization-${Date.now()}.json`;
const password = crypto.createHash('sha256').update(await fs.readFile('E:/hr-toolkit-lab/acceptance-ssh-20261015')).digest('base64url');
const replacement = crypto.createHash('sha256').update(password + '-fresh-recovery').digest('base64url');
const cases = [];
const ensure = (value, message) => { if (!value) throw new Error(message); };
let headers = {};
async function raw(route, method = 'GET', body) {
  return fetch(base + route, { method, headers: { ...headers, 'Content-Type': 'application/json' },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(180000) });
}
async function json(route, method, body) {
  const response = await raw(route, method, body);
  ensure(response.ok, `${route}: HTTP ${response.status}`);
  return response.json();
}
async function check(name, task) {
  const item = { name, status: 'RUNNING' }; cases.push(item);
  try { item.evidence = await task(); item.status = 'PASS'; console.log('PASS ' + name); return item.evidence; }
  catch (error) { item.status = 'FAIL'; item.error = error.message; throw error; }
  finally { await fs.writeFile(out, JSON.stringify(cases, null, 2)); }
}
let ready = false;
for (let n = 0; n < 240; n++) {
  try { if ((await raw('api/bootstrap')).ok) { ready = true; break; } } catch { /* Native cold start. */ }
  await new Promise(resolve => setTimeout(resolve, 1000));
}
ensure(ready, 'Fresh ordinary-user installation did not start');
await check('clean-install-generates-uninitialized-state-and-local-assets', async () => {
  const state = await json('api/bootstrap');
  if (!process.argv[2]) ensure(state.initializationState === 'UNINITIALIZED', 'Fresh directory was not uninitialized');
  const response = await fetch(base);
  const html = await response.text();
  ensure(response.ok && !/https?:\/\//.test(html), 'Initial shell requires an external asset');
  const assets = [...html.matchAll(/(?:src|href)="([^"]+)"/g)].map(match => match[1]);
  ensure(assets.some(path => path.endsWith('.js')) && assets.some(path => path.endsWith('.css')), 'Embedded shell assets are missing');
  for (const path of assets) ensure((await fetch(new URL(path, base))).ok, 'Embedded asset not served: ' + path);
  return { state, assets, note: 'HTML/assets tested locally without downloading runtime dependencies; not an all-network-packets audit.' };
});
const login = await raw('api/auth/login', 'POST', { username: 'admin', password: 'admin' });
ensure(login.ok, 'Fresh login rejected');
const auth = await login.json();
headers = { Cookie: login.headers.get('set-cookie').split(';')[0], 'X-CSRF-Token': auth.csrfToken,
  'X-Browser-Window-Id': 'fresh-initialization' };
if (process.argv[2] === 'inspect') {
  const capabilities = await json('api/capabilities');
  await fs.writeFile(out, JSON.stringify(capabilities, null, 2));
  for (const key of ['shell.open', 'db.terminal', 'logs.read', 'file.write'])
    console.log(JSON.stringify({ key, decision: capabilities[key] }));
  process.exit(0);
}
if (process.argv[2] !== 'security') {
await check('binding-missing-path-rejected-before-modules', async () => {
  const view = await json('api/init/draft');
  ensure(view.state === 'UNINITIALIZED' && !view.bindingVerified, 'Fresh directory reused an old binding');
  const response = await raw('api/init/bind', 'POST', { path: root + '/missing-application.yml',
    applicationName: 'Fresh acceptance', middlewareType: 'OTHER', databaseType: 'MYSQL', interfaceEnabled: false });
  ensure(response.status === 400 && !(await json('api/init/draft')).bindingVerified, 'Missing config was accepted');
  return { status: response.status, originalState: view.state };
});
await json('api/init/bind', 'POST', { path: '/home/appuser/aux-mysql-application-private.yml',
  applicationName: 'Fresh acceptance', middlewareType: 'OTHER', databaseType: 'MYSQL', interfaceEnabled: false });
await check('real-modules-verify-with-noexec-terminal-isolated', async () => {
  const states = {};
  for (const key of ['WORKSPACE', 'DATABASE', 'REDIS', 'LOGS', 'MIDDLEWARE', 'FILES', 'TERMINAL']) {
    const view = await json(`api/init/modules/${key}/verify`, 'POST', {});
    const module = view.modules.find(item => item.key === key);
    states[key] = { status: module.status, message: module.message };
    ensure(module.status === (key === 'TERMINAL' ? 'FAILED' : 'PASSED'), `Unexpected ${key} verification state: ${module.status}`);
  }
  for (const key of ['FRONTEND', 'WAR', 'INTERFACE', 'INJECTION', 'BACKUP'])
    await json(`api/init/modules/${key}/skip`, 'POST', {});
  return states;
});
await check('unavailable-confirmation-required-and-chinese-answer-saved', async () => {
  const completion = { secondaryPassword: password, secondaryPasswordConfirmation: password,
    securityQuestion: '实验环境名称', securityAnswer: '隔离实验环境', acceptUnavailable: false };
  const rejected = await raw('api/init/modules/complete', 'POST', completion);
  ensure(rejected.status === 400, 'Failed terminal did not require explicit confirmation');
  const done = await json('api/init/modules/complete', 'POST', { ...completion, acceptUnavailable: true });
  ensure(done.state === 'READY', 'Verified partial installation did not become ready');
  const capabilities = await json('api/capabilities');
  await fs.writeFile(out + '.capabilities.json', JSON.stringify(capabilities, null, 2));
  ensure(!capabilities['shell.open'].available && capabilities['db.terminal'].available
    && capabilities['logs.read'].available && capabilities['file.write'].available, 'Noexec terminal disabled unrelated capabilities');
  const metrics = await json('api/metrics?range=24h');
  ensure(metrics.logSeries.length && metrics.logUsage.bytes != null, 'Completion did not immediately collect the bound log usage');
  return { state: done.state, capabilities };
});
}
async function unlock(secret) {
  const grant = await json('api/security/unlock', 'POST', { windowId: 'fresh-initialization', password: secret });
  headers['X-Unlock-Token'] = grant.unlockToken;
}
await check('risk-gate-is-window-bound-and-db-usable-without-root', async () => {
  const locked = await raw('api/database/terminal/connect', 'POST', { temporary: false });
  ensure(locked.status === 403, 'Database terminal did not require secondary unlock');
  await unlock(password);
  ensure((await raw('api/terminal/ticket', 'POST', { windowId: 'fresh-initialization', columns: 80, rows: 24 })).status === 403,
    'Actual noexec terminal endpoint was not disabled');
  const first = await json('api/database/terminal/connect', 'POST', { temporary: false });
  ensure(first.connection.mode === 'hr_toolkit_acceptance', 'Fresh terminal bound the wrong MySQL database');
  const query = await json('api/database/terminal/execute', 'POST', { sql: 'SELECT DATABASE()', pageSize: 50 });
  ensure(query.result.rows[0][0] === 'hr_toolkit_acceptance', 'Fresh native query failed');
  headers['X-Browser-Window-Id'] = 'ungranted-window';
  const wrongWindow = await raw('api/database/terminal/connect', 'POST', { temporary: false });
  headers['X-Browser-Window-Id'] = 'fresh-initialization';
  ensure(wrongWindow.status === 403, 'Unlock token leaked to another browser window');
  await json('api/database/terminal/disconnect', 'POST', {});
  return { lockedStatus: locked.status, wrongWindowStatus: wrongWindow.status, queryRows: query.result.rows };
});
await check('recovery-wrong-answer-rejected-and-chinese-answer-resets-secondary-only', async () => {
  const question = await json('api/security/recovery-question');
  ensure(question.question === '实验环境名称', 'Chinese security question did not round-trip');
  const wrong = await raw('api/security/reset', 'POST', { answer: '错误的答案', newPassword: replacement, confirmation: replacement });
  ensure(!wrong.ok, 'Wrong security answer reset the password');
  const correct = await raw('api/security/reset', 'POST', { answer: '隔离实验环境', newPassword: replacement, confirmation: replacement });
  ensure(correct.status === 204, 'Correct Chinese answer did not reset the secondary password');
  const revoked = await raw('api/database/terminal/connect', 'POST', { temporary: false });
  ensure(revoked.status === 403, 'Old unlock grant survived its session recovery');
  const old = await raw('api/security/unlock', 'POST', { windowId: 'fresh-initialization', password });
  ensure(!old.ok, 'Old secondary password still unlocks after reset');
  await unlock(replacement);
  const config = await json('api/files/preview?path=' + encodeURIComponent(root + '/hr-toolkit.yml') + '&encoding=UTF-8');
  ensure(!config.content.includes(password) && !config.content.includes(replacement), 'Secondary password is stored in plaintext');
  return { wrongAnswerStatus: wrong.status, revokedGrantStatus: revoked.status, oldPasswordStatus: old.status,
    newPasswordAccepted: true, plaintextSecondaryAbsent: true };
});
console.log('PASS fresh ordinary-user initialization and recovery');
