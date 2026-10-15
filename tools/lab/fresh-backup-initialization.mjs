import fs from 'node:fs/promises';
import crypto from 'node:crypto';
import { execFileSync } from 'node:child_process';

const base = 'http://127.0.0.1:18196/hr-toolkit/';
const root = '/home/appuser/hr-toolkit-fresh-20261015';
const output = 'E:/hr-toolkit-lab/results-20261015';
const stamp = Date.now();
const inspect = process.argv[2] === 'inspect';
const resourceTest = process.argv[2] === 'resources';
const resume = process.argv[2] === 'resume' || inspect || resourceTest;
const cases = [];
const ensure = (value, message) => { if (!value) throw new Error(message); };
let headers = {};
async function raw(route, method = 'GET', body) {
  return fetch(base + route, { method, headers: { ...headers, 'Content-Type': 'application/json' },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(180000) });
}
async function request(route, method, body) {
  const response = await raw(route, method, body);
  ensure(response.ok, `${route}: HTTP ${response.status}`);
  if (response.status === 204) return null;
  return response.json();
}
async function check(name, task) {
  const item = { name, status: 'RUNNING' }; cases.push(item);
  try { item.evidence = await task(); item.status = 'PASS'; console.log('PASS ' + name); }
  catch (error) { item.status = 'FAIL'; item.error = error.message; throw error; }
  finally { await fs.writeFile(`${output}/fresh-backup-initialization-${stamp}.json`, JSON.stringify(cases, null, 2)); }
}
let boot;
const deadline = Date.now() + 300000;
while (Date.now() < deadline) {
  try { const response = await raw('api/bootstrap'); if (response.ok) { boot = await response.json(); break; } }
  catch { /* Isolated Java8 guest cold start. */ }
  await new Promise(resolve => setTimeout(resolve, 1000));
}
ensure(boot?.initializationState === (resume ? 'READY' : 'UNINITIALIZED'), 'Unexpected fresh-test installation state');
const login = await raw('api/auth/login', 'POST', { username: 'admin', password: 'admin' });
ensure(login.ok, 'Fresh login failed');
const auth = await login.json();
headers = { Cookie: login.headers.get('set-cookie').split(';')[0], 'X-CSRF-Token': auth.csrfToken,
  'X-Browser-Window-Id': 'fresh-backup-initialization' };
if (inspect) {
  const view = await request('api/database/backup');
  await fs.writeFile(`${output}/fresh-backup-inspect-${stamp}.json`, JSON.stringify(view, null, 2));
  console.log(JSON.stringify({ running: view.running, active: view.activeJob && { id: view.activeJob.id,
    status: view.activeJob.status, message: view.activeJob.message, stages: view.activeJob.stages },
    records: view.records.slice(0, 3).map(record => ({ id: record.id, status: record.status,
      message: record.message, sizeBytes: record.sizeBytes })) }));
  process.exit(0);
}
const secret = crypto.createHash('sha256').update(await fs.readFile('E:/hr-toolkit-lab/acceptance-ssh-20261015')).digest('base64url');
const osPassword = (await fs.readFile(`${output}/small-backup-password-private.txt`, 'utf8')).replace(/^\uFEFF/, '').trim();
if (!resume) {
await check('fresh-dm-binding-and-independent-essential-modules', async () => {
  const bound = await request('api/init/bind', 'POST', { path: '/home/appuser/aux-small-application-private.yml',
    applicationName: 'Fresh backup acceptance', middlewareType: 'OTHER', databaseType: 'DM', interfaceEnabled: false });
  ensure(bound.view.bindingVerified, 'Small isolated DM mode did not bind');
  for (const key of ['WORKSPACE', 'DATABASE', 'REDIS', 'LOGS', 'MIDDLEWARE', 'FILES']) {
    const view = await request(`api/init/modules/${key}/verify`, 'POST', {});
    ensure(view.modules.find(module => module.key === key)?.status === 'PASSED', `${key} did not pass`);
  }
  return { bindingVerified: true, stateBeforeCompletion: (await request('api/init/draft')).state };
});
await check('initialization-backup-failure-then-native-ssh-and-tool-discovery', async () => {
  const input = { host: '10.0.2.2', sshPort: 2240, username: 'hrtoolkitbackup', password: 'intentional-wrong-test-only',
    installationDirectory: '/opt/dmdbms', remoteDirectory: '/home/hrtoolkitbackup/hr-toolkit-backup',
    localDirectory: root + '/work/backups' };
  const failed = await request('api/init/modules/BACKUP/verify', 'POST', { backup: input });
  ensure(failed.modules.find(module => module.key === 'BACKUP')?.status === 'FAILED', 'Wrong SSH password was accepted');
  const passed = await request('api/init/modules/BACKUP/verify', 'POST', { backup: { ...input, password: osPassword } });
  ensure(passed.state === 'DRAFT' && passed.modules.find(module => module.key === 'BACKUP')?.status === 'PASSED',
    'Fresh module did not invoke actual SSH backup verification');
  const view = await request('api/database/backup');
  ensure(view.settings.verified && view.settings.dexpPath === '/opt/dmdbms/bin/dexp', 'Native DM tools were not discovered');
  return { failedStatus: 'FAILED', recoveredStatus: 'PASSED', dexp: view.settings.dexpPath };
});
await check('finish-enables-verified-backup-without-repeating-settings', async () => {
  for (const key of ['FRONTEND', 'WAR', 'INTERFACE', 'INJECTION', 'TERMINAL'])
    await request(`api/init/modules/${key}/skip`, 'POST', {});
  const ready = await request('api/init/modules/complete', 'POST', { secondaryPassword: secret,
    secondaryPasswordConfirmation: secret, securityQuestion: '实验环境名称', securityAnswer: '隔离实验环境', acceptUnavailable: true });
  ensure(ready.state === 'READY', 'Fresh backup installation did not finish');
  const capabilities = await request('api/capabilities');
  ensure(capabilities['db.backup.mode']?.available, 'Backup remains disabled after successful initialization');
  const grant = await request('api/security/unlock', 'POST', { windowId: 'fresh-backup-initialization', password: secret });
  headers['X-Unlock-Token'] = grant.unlockToken;
  return { state: ready.state, capability: capabilities['db.backup.mode'] };
});
}
await check('native-configuration-secret-boundary-and-immediate-backup-capability', async () => {
  const capabilities = await request('api/capabilities');
  ensure(capabilities['db.backup.mode']?.available, 'Backup is unavailable after initialization');
  const grant = await request('api/security/unlock', 'POST', { windowId: 'fresh-backup-initialization', password: secret });
  headers['X-Unlock-Token'] = grant.unlockToken;
  const proof = execFileSync('ssh', ['-i', 'E:/hr-toolkit-lab/acceptance-ssh-20261015', '-p', '2241',
    '-o', 'BatchMode=yes', 'root@127.0.0.1',
    `runuser -u appuser -- /opt/java/jdk1.8.0_291/bin/java -cp /home/appuser/hr-toolkit-aux.jar:/home/appuser/lab-probes ConfigSecretBoundaryProbe ${root}/hr-toolkit.yml`],
    { input: osPassword, encoding: 'utf8', timeout: 120000 });
  ensure(proof.includes('PASS NATIVE_CONFIG_OS_SECRET_ABSENT'), 'Persisted configuration secret boundary was not verified');
  return { dimpPersisted: true, osSecretAbsentOutsideAllowedDatabaseAndRedisFields: true, backupAvailable: true };
});
if (resourceTest) {
  await check('failed-native-ssh-verification-does-not-leak-connected-sessions', async () => {
    const sessions = () => Number(execFileSync('ssh', ['-i', 'E:/hr-toolkit-lab/acceptance-ssh-20261015',
      '-p', '2240', '-o', 'BatchMode=yes', 'root@127.0.0.1', 'pgrep -u hrtoolkitbackup -c -x sshd || true'],
      { encoding: 'utf8', timeout: 120000 }).trim());
    const input = { host: '10.0.2.2', sshPort: 2240, username: 'hrtoolkitbackup', password: osPassword,
      installationDirectory: '/opt/dmdbms', remoteDirectory: '/home/hrtoolkitbackup/hr-toolkit-backup',
      localDirectory: root + '/work/backups' };
    const before = sessions();
    let after;
    try {
      for (let index = 0; index < 3; index++) {
        const view = await request('api/settings/initialization/modules/BACKUP/verify', 'POST', {
          backup: { ...input, installationDirectory: '/opt/lab/no-dm-tools-for-test' },
        });
        ensure(view.modules.find(module => module.key === 'BACKUP')?.status === 'FAILED', 'Missing DM installation passed');
      }
      after = sessions();
      ensure(after === before, `Failed tool checks leaked SSH sessions: ${before} -> ${after}`);
      return { before, after, failedVerifications: 3 };
    } finally {
      const restored = await request('api/settings/initialization/modules/BACKUP/verify', 'POST', { backup: input });
      ensure(restored.modules.find(module => module.key === 'BACKUP')?.status === 'PASSED', 'Original native backup verification was not restored');
      await request('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
      console.log(`RESTORED verified backup settings; observed SSH sessions ${before} -> ${after}`);
    }
  });
  await request('api/security/lock', 'POST', { windowId: 'fresh-backup-initialization' });
  process.exit(0);
}
await check('fresh-native-schema-export-transfer-and-download', async () => {
  const started = await request('api/database/backup/schema', 'POST', {});
  const operationId = started.activeJob.id;
  let view;
  const deadline = Date.now() + 600000;
  while (Date.now() < deadline) {
    view = await request('api/database/backup');
    if (!view.running && view.records.some(record => record.id === operationId)) break;
    await new Promise(resolve => setTimeout(resolve, 2000));
  }
  await fs.writeFile(`${output}/fresh-native-backup-view-${stamp}.json`, JSON.stringify(view, null, 2));
  const record = view?.records.find(record => record.id === operationId);
  ensure(!view.running && record?.status === 'SUCCEEDED' && record.sizeBytes > 0, 'Fresh native schema backup did not succeed');
  const response = await raw(`api/database/backup/records/${record.id}/dmp`);
  ensure(response.ok, 'Fresh backup DMP could not be downloaded');
  const bytes = Buffer.from(await response.arrayBuffer());
  ensure(bytes.length === record.sizeBytes, 'Fresh DMP size differs from the retained record');
  const log = await raw(`api/database/backup/records/${record.id}/log`);
  ensure(log.ok, 'Fresh native export log is unavailable');
  const text = await log.text();
  ensure(/terminate export success/i.test(text), 'Native export did not report successful termination');
  await fs.writeFile(`${output}/fresh-native-backup-${stamp}.dmp`, bytes);
  await fs.writeFile(`${output}/fresh-native-backup-${stamp}.log`, text);
  return { id: record.id, status: record.status, sizeBytes: bytes.length,
    sha256: crypto.createHash('sha256').update(bytes).digest('hex'), file: record.filePath };
});
await request('api/security/lock', 'POST', { windowId: 'fresh-backup-initialization' });
console.log('PASS fresh appuser initialization, native non-root SSH and immediate schema backup');
