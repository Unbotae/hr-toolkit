import fs from 'node:fs/promises';
import crypto from 'node:crypto';
import { execFileSync, spawn } from 'node:child_process';
const base = 'http://127.0.0.1:18195/hr-toolkit/';
const output = 'E:/hr-toolkit-lab/results-20261015';
let ready = false;
for (let n = 0; n < 120; n++) {
  try { if ((await fetch(base + 'api/bootstrap', { signal: AbortSignal.timeout(2000) })).ok) { ready = true; break; } }
  catch { /* Cold start on the deliberately small auxiliary guest. */ }
  await new Promise(resolve => setTimeout(resolve, 2000));
}
if (!ready) throw new Error('Auxiliary console did not become ready');
const password = crypto.createHash('sha256').update(await fs.readFile('E:/hr-toolkit-lab/acceptance-ssh-20261015')).digest('base64url');
const response = await fetch(base + 'api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ username: 'admin', password: 'admin' }) });
if (!response.ok) throw new Error('Auxiliary login: ' + response.status);
const auth = await response.json();
const headers = { Cookie: response.headers.get('set-cookie').split(';')[0], 'Content-Type': 'application/json', 'X-CSRF-Token': auth.csrfToken };
async function request(route, method = 'GET', body) {
  const response = await fetch(base + route, { method, headers, ...(body === undefined ? {} : { body: JSON.stringify(body) }) });
  const text = await response.text();
  if (!response.ok) throw new Error(`${route}: ${response.status} ${text}`);
  return JSON.parse(text);
}
async function unlock() {
  const grant = await request('api/security/unlock', 'POST', { windowId: 'auxiliary-lab', password });
  headers['X-Browser-Window-Id'] = 'auxiliary-lab'; headers['X-Unlock-Token'] = grant.unlockToken;
}
async function refreshSession() {
  const response = await fetch(base + 'api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: 'admin', password: 'admin' }) });
  if (!response.ok) throw new Error('Auxiliary session refresh failed');
  headers.Cookie = response.headers.get('set-cookie').split(';')[0];
  headers['X-CSRF-Token'] = (await response.json()).csrfToken;
  await unlock();
}
function auxiliarySsh(command) {
  return execFileSync('ssh', ['-i', 'E:/hr-toolkit-lab/acceptance-ssh-20261015', '-p', '2241',
    '-o', 'BatchMode=yes', 'root@127.0.0.1', command], { encoding: 'utf8', timeout: 120000 });
}
async function waitBackup(previousIds) {
  for (let n = 0; n < 180; n++) {
    const view = await request('api/database/backup');
    const record = view.records.find(record => !previousIds.includes(record.id));
    if (record && !view.running) {
      if (record.status !== 'SUCCEEDED' || record.sizeBytes < 1) throw new Error('Native backup did not succeed: ' + record.message);
      return record;
    }
    await new Promise(resolve => setTimeout(resolve, 2000));
  }
  throw new Error('Native small-schema backup exceeded observation window');
}
const action = process.argv[2];
let result;
if (action === 'partial') {
  await request('api/init/bind', 'POST', { applicationName: '跨节点权限验收', middlewareType: 'OTHER', databaseType: 'DM',
    interfaceEnabled: false, path: '/home/appuser/aux-application-bad-private.yml' });
  let view;
  for (const key of ['WORKSPACE','DATABASE','REDIS','LOGS','MIDDLEWARE','FILES','TERMINAL']) {
    view = await request(`api/init/modules/${key}/verify`, 'POST', {});
    console.log(key, view.modules.find(module => module.key === key)?.status);
  }
  for (const key of ['FRONTEND','WAR','INTERFACE','INJECTION','BACKUP']) await request(`api/init/modules/${key}/skip`, 'POST', {});
  view = await request('api/init/modules/complete', 'POST', { secondaryPassword: password, secondaryPasswordConfirmation: password,
    securityQuestion: '本地测试场景', securityAnswer: '隔离实验环境', acceptUnavailable: true });
  const capabilities = await request('api/capabilities');
  await fs.writeFile(output + '/aux-partial-observation.json', JSON.stringify({ view, capabilities }, null, 2));
  if (view.state !== 'READY' || capabilities['db.terminal'].available || !capabilities['logs.read'].available || !capabilities['redis.flushdb'].available)
    throw new Error('Partial initialization did not isolate unavailable database capability');
  result = { view, capabilities };
} else if (action === 'rebind') {
  await unlock();
  const binding = await request('api/settings/initialization/bind', 'POST', { applicationName: '跨节点权限验收', middlewareType: 'BES', databaseType: 'DM',
    interfaceEnabled: false, path: '/home/appuser/aux-application-private.yml' });
  await fs.writeFile(output + '/aux-rebind-before-verification.json', JSON.stringify(binding.view, null, 2));
  result = await request('api/settings/initialization/modules/DATABASE/verify', 'POST', {});
} else if (action === 'finish' || action === 'small-binding') {
  await unlock();
  if (action === 'small-binding') await request('api/settings/initialization/bind', 'POST', {
    applicationName: '独立备份验证模式', middlewareType: 'OTHER', databaseType: 'DM', interfaceEnabled: false,
    path: '/home/appuser/aux-small-application-private.yml' });
  for (const key of ['WORKSPACE','DATABASE','REDIS','LOGS','MIDDLEWARE','FILES','TERMINAL']) {
    const view = await request(`api/settings/initialization/modules/${key}/verify`, 'POST', {});
    if (view.modules.find(module => module.key === key)?.status !== 'PASSED') throw new Error('Auxiliary verification failed: ' + key);
  }
  for (const key of ['FRONTEND','WAR','INTERFACE','INJECTION','BACKUP']) await request(`api/settings/initialization/modules/${key}/skip`, 'POST', {});
  if ((await request('api/capabilities'))['db.terminal'].available) throw new Error('New binding became usable before final confirmation');
  const view = await request('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
  const capabilities = await request('api/capabilities');
  if (view.state !== 'READY' || !capabilities['db.terminal'].available || capabilities['tomcat.control'].available) throw new Error('BES isolated capabilities incorrect');
  await request('api/database/terminal/connect', 'POST', { temporary: false });
  const query = await request('api/database/terminal/execute', 'POST', { sql: action === 'small-binding'
    ? 'SELECT COUNT(*) AS N FROM T_ACCEPT' : 'SELECT COUNT(*) AS N FROM HR_TOOLKIT_ACCEPT_20261015', pageSize: 50 });
  if (query.result.status !== 'SUCCEEDED' || Number(query.result.rows[0][0]) !== (action === 'small-binding' ? 1 : 124)) throw new Error('Cross-node actual database query failed');
  await request('api/database/terminal/disconnect', 'POST', {});
  result = { view, capabilities, query };
} else if (action === 'verify-backup') {
  await unlock();
  const osPassword = (await fs.readFile(output + '/small-backup-password-private.txt', 'utf8')).replace(/^\uFEFF/, '').trim();
  result = await request('api/database/backup/verify', 'POST', { host: '10.0.2.2', sshPort: 2240,
    username: 'hrtoolkitbackup', password: osPassword, installationDirectory: '/opt/dmdbms',
    remoteDirectory: '/home/hrtoolkitbackup/hr-toolkit-backup', localDirectory: '/home/appuser/hr-toolkit-aux/work/backups' });
  if (process.argv[3] === 'disable-schedule') {
    result = await request('api/database/backup/schedule', 'PUT', { enabled: false, cycle: result.settings.cycle,
      weekday: result.settings.weekday, hour: result.settings.hour, retentionCopies: result.settings.retentionCopies,
      retentionDays: result.settings.retentionDays, fileVersion: result.settings.fileVersion });
    auxiliarySsh('timedatectl set-ntp true');
  }
} else if (action === 'security-gates') {
  result = [];
  for (const route of ['bind','modules/DATABASE/verify','modules/DATABASE/skip','modules/complete','application/detect','application/select','select','complete']) {
    const response = await fetch(base + 'api/init/' + route, { method: 'POST', headers, body: '{}' });
    if (response.status !== 403) throw new Error('First-run API bypass: ' + route + ': ' + response.status);
    result.push({ route, status: response.status });
  }
} else if (action === 'manual-backup') {
  await unlock();
  const before = await request('api/database/backup');
  await request('api/database/backup/schema', 'POST', { schema: before.schema });
  const record = await waitBackup(before.records.map(record => record.id));
  const response = await fetch(base + `api/database/backup/records/${record.id}/dmp`, { headers });
  if (!response.ok) throw new Error('Cross-node DMP download failed');
  const bytes = Buffer.from(await response.arrayBuffer());
  if (bytes.length !== record.sizeBytes) throw new Error('Cross-node backup transfer size mismatch');
  await fs.writeFile(output + '/aux-small-manual.dmp', bytes);
  result = { record, downloadedBytes: bytes.length, sha256: crypto.createHash('sha256').update(bytes).digest('hex') };
} else if (action === 'module-save-boundaries') {
  await unlock();
  const initial = await request('api/init/draft');
  const original = initial.applicationConfig.logDirectory;
  auxiliarySsh('mkdir -p /home/appuser/hr-toolkit-aux/logs-revalidation');
  const verified = await request('api/settings/initialization/modules/LOGS/verify', 'POST', {
    paths: { applicationLogDirectory: '/home/appuser/hr-toolkit-aux/logs-revalidation' } });
  if ((await request('api/capabilities'))['db.terminal'].available) throw new Error('Edited module bypassed final confirmation');
  auxiliarySsh('sh /home/appuser/auxiliary-config-write-fault.sh prepare');
  let rejectedStatus;
  try {
    const response = await fetch(base + 'api/settings/initialization/complete', { method: 'POST', headers,
      body: JSON.stringify({ acceptUnavailable: true }) });
    rejectedStatus = response.status;
    if (response.ok || (await request('api/capabilities'))['db.terminal'].available) throw new Error('Failed write unlocked capabilities');
  } finally { auxiliarySsh('sh /home/appuser/auxiliary-config-write-fault.sh cleanup'); }
  await request('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
  if (!(await request('api/capabilities'))['db.terminal'].available) throw new Error('Confirmed configuration stayed locked');
  await request('api/settings/initialization/modules/LOGS/verify', 'POST', { paths: { applicationLogDirectory: original } });
  await request('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
  result = { editedModule: verified.modules.find(module => module.key === 'LOGS'), rejectedStatus,
    lockedUntilConfirmation: true, saveFailureKeptLocked: true, originalLogDirectoryRestored: true };
} else if (action === 'automatic-retention') {
  await unlock();
  const cases = [];
  for (let run = 0; run < 4; run++) {
    let current = await request('api/database/backup');
    if (run === 3) {
      auxiliarySsh(`sh /home/appuser/advance-auxiliary-clock.sh '${new Date(Date.parse(current.polledAt) + 2 * 86400000).toISOString()}'`);
      await refreshSession(); current = await request('api/database/backup');
    }
    const nextHour = (new Date(current.polledAt).getUTCHours() + 1) % 24;
    const scheduled = await request('api/database/backup/schedule', 'PUT', { enabled: true, cycle: 'DAILY', weekday: 1,
      hour: nextHour, retentionCopies: 2, retentionDays: run === 3 ? 1 : 30, fileVersion: '' });
    const due = scheduled.settings.nextRunAt;
    auxiliarySsh(`sh /home/appuser/advance-auxiliary-clock.sh '${new Date(Date.parse(due) + 2000).toISOString()}'`);
    await refreshSession();
    const record = await waitBackup(current.records.map(record => record.id));
    await new Promise(resolve => setTimeout(resolve, 500));
    const stored = JSON.parse(auxiliarySsh('cat /home/appuser/hr-toolkit-aux/work/database-backup/records.json'));
    const available = stored.filter(record => record.kind === 'SCHEMA_AUTO' && record.status === 'SUCCEEDED' && record.fileAvailable);
    if (available.length !== (run === 3 ? 1 : Math.min(run + 1, 2))) throw new Error('Retention did not enforce count/days OR');
    for (const item of stored.filter(record => record.kind === 'SCHEMA_AUTO')) {
      if (!/^\/home\/appuser\/hr-toolkit-aux\/work\/backups\/[A-Za-z0-9_.-]+$/.test(item.filePath)) throw new Error('Unexpected fixture backup path');
      auxiliarySsh(`test ${item.fileAvailable ? '-s' : '! -e'} '${item.filePath}'`);
    }
    cases.push({ run: run + 1, due, record, available: available.map(record => record.id) });
    await fs.writeFile(output + '/aux-automatic-retention-progress.json', JSON.stringify(cases, null, 2));
    const view = await request('api/database/backup');
    await request('api/database/backup/schedule', 'PUT', { enabled: false, cycle: 'DAILY', weekday: 1,
      hour: view.settings.hour, retentionCopies: 2, retentionDays: run === 3 ? 1 : 30, fileVersion: '' });
    console.log('NATIVE_AUTO_RETENTION', run + 1, record.sizeBytes, available.length);
  }
  result = { cases };
} else if (action === 'retry-binding-change') {
  await unlock();
  const before = await request('api/database/backup');
  if (before.schema !== 'HR_TOOLKIT_AUTO_ACCEPT_20261015') throw new Error('Expected isolated schema');
  const plan = { enabled: true, cycle: 'DAILY', weekday: 1, hour: (new Date(before.polledAt).getUTCHours() + 1) % 24,
    retentionCopies: 2, retentionDays: 30, fileVersion: '' };
  const scheduled = await request('api/database/backup/schedule', 'PUT', plan);
  const fault = spawn('ssh', ['-i', 'E:/hr-toolkit-lab/acceptance-ssh-20261015', '-p', '2240', '-o', 'BatchMode=yes',
    'root@127.0.0.1', 'sh /opt/lab/dexp-fault-window.sh 60'], { stdio: ['ignore','pipe','pipe'] });
  const restored = new Promise((resolve, reject) => { fault.once('exit', code => code === 0 ? resolve() : reject(new Error('Fault restore: ' + code))); fault.once('error', reject); });
  restored.catch(() => {});
  await new Promise((resolve, reject) => { let text = ''; fault.stdout.on('data', chunk => { text += chunk; if (text.includes('DEXP_FAULT_ARMED')) resolve(); }); fault.once('error', reject); });
  try {
    auxiliarySsh(`sh /home/appuser/advance-auxiliary-clock.sh '${new Date(Date.parse(scheduled.settings.nextRunAt) + 2000).toISOString()}'`);
    await refreshSession();
    let first;
    for (let n = 0; n < 90; n++) {
      const view = await request('api/database/backup');
      first = view.records.find(record => !before.records.some(old => old.id === record.id));
      if (first) break;
      await new Promise(resolve => setTimeout(resolve, 2000));
    }
    if (first?.status !== 'FAILED') throw new Error('Expected native first-attempt failure');
    await request('api/settings/initialization/bind', 'POST', { applicationName: '独立备份验证模式', middlewareType: 'OTHER', databaseType: 'DM',
      interfaceEnabled: false, path: '/home/appuser/aux-small-application-private.yml' });
    await restored;
    let final;
    for (let n = 0; n < 180; n++) {
      final = await request('api/database/backup');
      if (!final.running) break;
      await new Promise(resolve => setTimeout(resolve, 2000));
    }
    const attempts = final.records.filter(record => !before.records.some(old => old.id === record.id));
    if (final.running || attempts.length !== 1 || attempts[0].status !== 'FAILED') throw new Error('Old retry executed against new binding');
    const notifications = await request('api/notifications');
    if (!notifications.events.some(event => event.resourceKey === 'DB_BACKUP_BINDING_CHANGED')) throw new Error('Missing binding-change notification');
    result = { attempts, cancelledAfterBindingChange: true, nativeToolRestored: true, warning: 'DB_BACKUP_BINDING_CHANGED' };
  } finally { await restored; }
} else if (action === 'missed-schedule') {
  await unlock();
  const before = await request('api/database/backup');
  const nextHour = (new Date(before.polledAt).getUTCHours() + 1) % 24;
  const plan = { enabled: true, cycle: 'DAILY', weekday: 1, hour: nextHour, retentionCopies: 2, retentionDays: 30, fileVersion: '' };
  const scheduled = await request('api/database/backup/schedule', 'PUT', plan);
  const missedUntil = new Date(Date.parse(scheduled.settings.nextRunAt) + 2 * 86400000 + 2000).toISOString();
  auxiliarySsh('sh /home/appuser/stop-auxiliary-console.sh');
  auxiliarySsh(`sh /home/appuser/advance-auxiliary-clock.sh '${missedUntil}'`);
  auxiliarySsh('sh /home/appuser/start-auxiliary-console.sh');
  let ready = false;
  for (let n = 0; n < 120; n++) {
    try { if ((await fetch(base + 'api/bootstrap', { signal: AbortSignal.timeout(2000) })).ok) { ready = true; break; } } catch { }
    await new Promise(resolve => setTimeout(resolve, 2000));
  }
  if (!ready) throw new Error('Auxiliary restart did not become ready');
  await refreshSession();
  await new Promise(resolve => setTimeout(resolve, 32000));
  const after = await request('api/database/backup');
  const notifications = await request('api/notifications');
  if (after.running || after.records.length !== before.records.length) throw new Error('Missed backups were incorrectly replayed');
  const warning = notifications.events.find(event => event.resourceKey === 'DB_BACKUP_MISSED');
  if (!warning || !JSON.stringify(warning).includes('3 次')) throw new Error('Missing exact missed-run count');
  if (Date.parse(after.settings.nextRunAt) <= Date.parse(after.polledAt)) throw new Error('Next schedule is not in the future');
  const nextPlan = { ...plan, hour: (new Date(after.polledAt).getUTCHours() + 1) % 24 };
  const next = await request('api/database/backup/schedule', 'PUT', nextPlan);
  auxiliarySsh(`sh /home/appuser/advance-auxiliary-clock.sh '${new Date(Date.parse(next.settings.nextRunAt) + 2000).toISOString()}'`);
  await refreshSession();
  const record = await waitBackup(after.records.map(record => record.id));
  await request('api/database/backup/schedule', 'PUT', { ...nextPlan, enabled: false });
  auxiliarySsh('timedatectl set-ntp true');
  result = { missedUntil, missedWarning: warning, noReplayRecordCount: after.records.length,
    resumedRecord: record, nextRunBeforeResume: after.settings.nextRunAt };
} else { throw new Error('Unknown auxiliary action'); }
await fs.writeFile(`${output}/aux-${action}.json`, JSON.stringify(result, null, 2));
console.log('AUXILIARY_ACCEPTANCE_PASSED', action);
