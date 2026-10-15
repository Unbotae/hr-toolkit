import fs from 'node:fs/promises';
import crypto from 'node:crypto';
import path from 'node:path';
import { execFileSync, spawn } from 'node:child_process';

// Test harness for the isolated VM, never a customer endpoint.
const base = 'http://127.0.0.1:18194/hr-toolkit/';
const lab = 'E:/hr-toolkit-lab';
const out = path.join(lab, 'results-20261015');
await fs.mkdir(out, { recursive: true });
let ready = false;
const readyDeadline = Date.now() + 120000;
while (Date.now() < readyDeadline) {
  try {
    const response = await fetch(base + 'api/bootstrap', { signal: AbortSignal.timeout(3000) });
    if (response.ok) { ready = true; break; }
  } catch { /* The isolated console may still be loading its embedded runtime. */ }
  await new Promise(resolve => setTimeout(resolve, 500));
}
if (!ready) throw new Error('Lab console did not expose its login endpoint within 120 seconds');
const login = await fetch(base + 'api/auth/login', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ username: 'admin', password: process.env.LAB_LOGIN_PASSWORD || 'admin' }),
});
if (!login.ok) throw new Error('Lab login failed: ' + login.status);
const auth = await login.json();
const cookie = login.headers.get('set-cookie').split(';')[0];
const password = crypto.createHash('sha256')
  .update(await fs.readFile(path.join(lab, 'acceptance-ssh-20261015'))).digest('base64url');
const windowId = 'standalone-lab-acceptance';
const unlock = await fetch(base + 'api/security/unlock', {
  method: 'POST', headers: { Cookie: cookie, 'Content-Type': 'application/json', 'X-CSRF-Token': auth.csrfToken },
  body: JSON.stringify({ windowId, password }),
});
if (!unlock.ok) throw new Error('Lab unlock failed: ' + unlock.status);
const grant = await unlock.json();
const headers = { Cookie: cookie, 'Content-Type': 'application/json', 'X-CSRF-Token': auth.csrfToken,
  'X-Browser-Window-Id': windowId, 'X-Unlock-Token': grant.unlockToken };
async function request(route, method = 'GET', data, requestHeaders = headers) {
  const response = await fetch(base + route, { method, headers: requestHeaders,
    ...(data === undefined ? {} : { body: JSON.stringify(data) }) });
  const text = await response.text();
  if (!response.ok) throw new Error(`${response.status} ${text}`);
  return JSON.parse(text);
}
async function save(name, value) {
  await fs.writeFile(path.join(out, name + '.json'), JSON.stringify(value, null, 2));
}
async function refreshLabSession() {
  const response = await fetch(base + 'api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: 'admin', password: process.env.LAB_LOGIN_PASSWORD || 'admin' }) });
  if (!response.ok) throw new Error('Lab session refresh failed');
  const session = await response.json();
  headers.Cookie = response.headers.get('set-cookie').split(';')[0];
  headers['X-CSRF-Token'] = session.csrfToken;
  const unlock = await fetch(base + 'api/security/unlock', { method: 'POST', headers,
    body: JSON.stringify({ windowId, password }) });
  if (!unlock.ok) throw new Error('Lab unlock refresh failed');
  headers['X-Unlock-Token'] = (await unlock.json()).unlockToken;
}
const [action, ...args] = process.argv.slice(2);
let value;
if (action === 'upload') {
  const [kind, file] = args;
  const { size } = await fs.stat(file);
  const upload = await request('api/packages/upload/init', 'POST', {
    kind, name: kind === 'FRONTEND' ? 'webapp.zip' : kind === 'INTERFACE' ? 'longshine-api.jar' : 'longshine.war', size,
  });
  const handle = await fs.open(file, 'r');
  let offset = 0;
  try {
    while (offset < size) {
      const chunk = Buffer.alloc(Math.min(1024 * 1024, size - offset));
      const { bytesRead } = await handle.read(chunk, 0, chunk.length, offset);
      if (!bytesRead) throw new Error('Unexpected end of package');
      const response = await fetch(base + `api/packages/upload/${upload.id}/chunk?kind=${kind}&offset=${offset}`, {
        method: 'POST', headers: { ...headers, 'Content-Type': 'application/octet-stream' }, body: chunk.subarray(0, bytesRead),
      });
      if (!response.ok) throw new Error(`${response.status} ${await response.text()}`);
      offset += bytesRead;
      if (offset % (32 * 1024 * 1024) === 0 || offset === size) console.log(`UPLOAD ${offset}/${size}`);
    }
    value = await request(`api/packages/upload/${upload.id}/complete?kind=${kind}`, 'POST', {});
  } catch (error) {
    await request(`api/packages/upload/${upload.id}/cancel?kind=${kind}`, 'POST', {}).catch(() => {});
    throw error;
  } finally { await handle.close(); }
} else if (action === 'start') {
  value = await request(`api/packages/${args[0]}/start`, 'POST', { clearRedis: true });
} else if (action === 'rollback') {
  value = await request(`api/packages/records/${args[0]}/rollback`, 'POST', { kind: args[1] });
} else if (action === 'tomcat') {
  value = await request(`api/middleware/tomcat/${args[0]}`, 'POST', {});
} else if (action === 'poll') {
  const [route, name] = args;
  let previous = '';
  for (let n = 0; n < 360; n++) {
    value = await request(route);
    await save(name, value);
    const job = value.activeJob || value.operation || value.job;
    const current = JSON.stringify({ id: job?.id, status: job?.status, message: job?.message,
      stages: job?.stages?.map(s => `${s.key}:${s.status}`) });
    if (current !== previous) console.log(current);
    previous = current;
    if (!job || job.status !== 'RUNNING') break;
    await new Promise(resolve => setTimeout(resolve, 10000));
  }
} else if (action === 'package-rejections') {
  const before = await request('api/packages');
  const indexRoute = 'api/files/download?path=' + encodeURIComponent('/opt/hr3/webapp/Index.html');
  async function currentIndex() {
    const response = await fetch(base + indexRoute, { headers });
    if (!response.ok) throw new Error('Current frontend entry download failed: ' + response.status);
    return Buffer.from(await response.arrayBuffer());
  }
  const original = await currentIndex();
  const hash = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
  const cases = [];
  for (const file of args) {
    const bytes = await fs.readFile(file);
    const upload = await request('api/packages/upload/init', 'POST', { kind: 'FRONTEND', name: 'webapp.zip', size: bytes.length });
    const appended = await fetch(base + `api/packages/upload/${upload.id}/chunk?kind=FRONTEND&offset=0`,
      { method: 'POST', headers: { ...headers, 'Content-Type': 'application/octet-stream' }, body: bytes });
    if (!appended.ok) throw new Error('Invalid archive fixture upload failed: ' + appended.status);
    const response = await fetch(base + `api/packages/upload/${upload.id}/complete?kind=FRONTEND`,
      { method: 'POST', headers, body: '{}' });
    const body = await response.text();
    const after = await request('api/packages');
    const current = await currentIndex();
    if (response.status !== 400 || hash(current) !== hash(original) || after.records.length !== before.records.length)
      throw new Error('Invalid archive changed the current deployment or was not rejected');
    cases.push({ archive: path.basename(file), status: response.status, error: JSON.parse(body).error,
      unchangedIndexSha256: hash(current), deploymentRecordsUnchanged: true });
    console.log('PASS invalid frontend archive rejected without deployment: ' + path.basename(file));
  }
  value = { cases };
} else if (action === 'final-small-backup') {
  const schema = 'HR_TOOLKIT_AUTO_ACCEPT_20261015';
  const databasePassword = (await fs.readFile(path.join(out, 'small-backup-password-private.txt'), 'utf8'))
    .replace(/^\uFEFF/, '').trim();
  const started = await request('api/database/backup/schema', 'POST', {
    databaseUsername: schema, databasePassword, schema, fileName: 'final_small_' + Date.now() + '.dmp',
  });
  const id = started.activeJob.id;
  let current;
  const deadline = Date.now() + 600000;
  while (Date.now() < deadline) {
    current = await request('api/database/backup');
    if (!current.running && current.records.some(record => record.id === id)) break;
    await new Promise(resolve => setTimeout(resolve, 2000));
  }
  const record = current?.records.find(item => item.id === id);
  if (current?.running || record?.status !== 'SUCCEEDED' || record.sizeBytes <= 0)
    throw new Error('Final small-mode native export did not succeed');
  const download = await fetch(base + `api/database/backup/records/${id}/dmp`, { headers });
  if (!download.ok) throw new Error('Final backup download failed');
  const bytes = Buffer.from(await download.arrayBuffer());
  const logResponse = await fetch(base + `api/database/backup/records/${id}/log`, { headers });
  if (!logResponse.ok) throw new Error('Final backup log download failed');
  const log = await logResponse.text();
  if (bytes.length !== record.sizeBytes || !/terminate export success/i.test(log))
    throw new Error('Final backup size or native termination evidence is invalid');
  await fs.writeFile(path.join(out, 'final-small-backup.dmp'), bytes);
  await fs.writeFile(path.join(out, 'final-small-backup.log'), log);
  value = { id, status: record.status, sizeBytes: bytes.length,
    sha256: crypto.createHash('sha256').update(bytes).digest('hex'), filePath: record.filePath };
  console.log('PASS final Java8 native small-mode export, transfer, DMP download and log');
} else if (action === 'request') {
  value = await request(args[0], args[1] || 'GET', args[2] ? JSON.parse(args[2]) : undefined);
} else if (action === 'configure-tomcat-wait') {
  const verified = await request('api/settings/initialization/modules/MIDDLEWARE/verify', 'POST', {
    middlewareType: 'TOMCAT', paths: { tomcatHome: '/opt/apache-tomcat-9.0.31', tomcatStartupTimeoutSeconds: 1800 },
  });
  if (verified.modules.find(module => module.key === 'MIDDLEWARE')?.status !== 'PASSED'
    || verified.paths.tomcatStartupTimeoutSeconds !== 1800) throw new Error('Configured Tomcat wait was not verified/read back');
  await request('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
  const confirmed = (await request('api/capabilities'))['package.war'];
  if (!confirmed?.available) throw new Error('Confirmed middleware settings did not restore WAR capability');
  value = { tomcatStartupTimeoutSeconds: verified.paths.tomcatStartupTimeoutSeconds, confirmed };
} else if (action === 'frontend-permission-failure') {
  const ssh = command => execFileSync('ssh', ['-i', path.join(lab, 'acceptance-ssh-20261015'),
    '-p', '2240', '-o', 'BatchMode=yes', 'root@127.0.0.1', command], { encoding: 'utf8', timeout: 120000 }).trim();
  const before = await request('api/packages');
  if (before.activeJob?.status === 'RUNNING') throw new Error('Another package task is active');
  if (before.packages.FRONTEND.currentPath !== '/opt/hr3/webapp') throw new Error('Unexpected frontend target');
  const source = before.records.find(record => record.kind === 'FRONTEND' && record.status === 'SUCCEEDED' && record.packagePath);
  if (!source) throw new Error('No retained frontend version for permission test');
  ssh('test -d /opt/hr3/webapp && test ! -L /opt/hr3/webapp');
  const originalMode = ssh('stat -c %a /opt/hr3/webapp');
  if (!/^[0-7]{3,4}$/.test(originalMode)) throw new Error('Invalid original directory mode');
  const originalSha = ssh('sha256sum /opt/hr3/webapp/Index.html').split(/\s+/)[0];
  let final;
  try {
    ssh('chmod 0555 /opt/hr3/webapp');
    ssh('runuser -u appuser -- test ! -w /opt/hr3/webapp');
    const response = await fetch(base + `api/packages/records/${source.id}/rollback`, {
      method: 'POST', headers, body: JSON.stringify({ kind: 'FRONTEND' }),
    });
    const rejection = await response.json();
    final = await request('api/packages');
    if (response.status !== 403 || rejection.error?.code !== 'FRONTEND_PATH_NOT_VERIFIED'
        || ssh('sha256sum /opt/hr3/webapp/Index.html').split(/\s+/)[0] !== originalSha
        || final.records.length !== before.records.length || final.activeJob?.id !== before.activeJob?.id)
      throw new Error('Unwritable frontend target was not rejected before deployment');
    final = { status: response.status, error: rejection.error, deploymentUnchanged: true, noJobStarted: true };
    console.log('PASS non-root frontend permission failure denied before any job or deployment');
  } finally {
    ssh(`chmod ${originalMode} /opt/hr3/webapp`);
    if (ssh('stat -c %a /opt/hr3/webapp') !== originalMode) throw new Error('Directory permissions were not restored');
  }
  value = { failure: final, originalSha, originalMode, permissionsRestored: true };
} else if (action === 'interface-port-failure') {
  const ssh = command => execFileSync('ssh', ['-i', path.join(lab, 'acceptance-ssh-20261015'),
    '-p', '2240', '-o', 'BatchMode=yes', 'root@127.0.0.1', command], { encoding: 'utf8', timeout: 120000 }).trim();
  const jar = '/opt/hr3/interface/longshine-api-1.0.4.jar';
  const configFile = '/opt/hr3/interface/application.yml';
  let targetProcessSeen = '';
  const hash = file => {
    if (!/^\/opt\/(?:hr3\/interface\/(?:longshine-api-1\.0\.4\.jar|application\.yml)|hr3\/toolkit-work\/package-upgrade\/versions\/interface\/[A-Za-z0-9_.-]+)$/.test(file))
      throw new Error('Unexpected interface acceptance path');
    return ssh(`sha256sum '${file}'`).split(/\s+/)[0];
  };
  async function waitJob(label) {
    const deadline = Date.now() + 780000;
    let last;
    while (Date.now() < deadline) {
      const view = await request('api/packages');
      await save(label, view);
      const state = JSON.stringify({ id: view.activeJob?.id, status: view.activeJob?.status,
        stages: view.activeJob?.stages.map(stage => stage.key + ':' + stage.status) });
      if (label === 'interface-port-failure' && !targetProcessSeen
          && view.activeJob?.stages.some(stage => stage.key === 'START' && stage.status === 'RUNNING')) {
        targetProcessSeen = ssh("pgrep -f '^(java|/opt/java/temurin8/bin/java) .* -jar /opt/hr3/interface/longshine-api-1.0.4.jar( |$)' || true");
      }
      if (state !== last) console.log(state);
      last = state;
      if (view.activeJob && view.activeJob.status !== 'RUNNING') return view;
      await new Promise(resolve => setTimeout(resolve, 2000));
    }
    throw new Error('Interface operation exceeded the isolated observation window');
  }
  const before = await request('api/packages');
  if (before.activeJob?.status === 'RUNNING') throw new Error('Another package task is active');
  const settings = before.interfaceSettings;
  const health = new URL(settings.healthUrl);
  if (settings.jarPath !== jar || settings.port !== 19095 || health.hostname !== '127.0.0.1'
      || health.port !== '19095' || !/^\/[A-Za-z0-9_./-]+$/.test(health.pathname) || health.search)
    throw new Error('Unexpected isolated interface target or health URL');
  const originalHash = hash(jar), originalConfigHash = hash(configFile);
  const applicationErrorBefore = ssh('cat /opt/hr3/log_path/api-lab/error/longshine.error.log');
  const tomcat = ssh("pgrep -f '^/opt/java/temurin8/bin/java .*org.apache.catalina.startup.Bootstrap start$'");
  const databaseProcess = ssh('pgrep -x dmserver');
  if (!/^[0-9]+$/.test(databaseProcess)) throw new Error('Expected one isolated DM process');
  const databaseStarted = ssh(`ps -p ${databaseProcess} -o lstart=`);
  const source = before.records.find(record => record.kind === 'INTERFACE' && record.packagePath
    && hash(record.packagePath) !== originalHash);
  if (!source) throw new Error('No different retained interface version');
  const targetHash = hash(source.packagePath);
  const protection = '/opt/lab/interface-before-port-conflict-' + Date.now() + '.jar';
  ssh(`test ! -e '${protection}' && cp /opt/hr3/interface/longshine-api-1.0.4.jar '${protection}'`);
  let failure, recovery;
  try {
    await request('api/packages/interface/settings', 'PUT', { ...settings, healthUrl: '', startupTimeoutSeconds: 240 });
    ssh('sh /opt/lab/interface-port-conflict.sh arm');
    await request(`api/packages/records/${source.id}/rollback`, 'POST', { kind: 'INTERFACE' });
    failure = await waitJob('interface-port-failure');
    const held = ssh('cat /opt/lab/interface-port-conflict.log');
    const startup = ssh('tail -n 250 /opt/hr3/interface/nohup.out');
    const applicationErrorAfter = ssh('cat /opt/hr3/log_path/api-lab/error/longshine.error.log');
    const errorLogRotated = !applicationErrorAfter.startsWith(applicationErrorBefore);
    const failureOutput = startup + '\n' + (errorLogRotated ? applicationErrorAfter
      : applicationErrorAfter.slice(applicationErrorBefore.length));
    await fs.writeFile(path.join(out, 'interface-port-native-startup.log'), failureOutput);
    const nativeBindFailure = /already in use|BindException|Address already in use/i.test(failureOutput);
    const targetStillRunningWithoutOwnListener = /目标接口进程尚未持有配置端口/.test(failure.activeJob.message);
    await save('interface-port-observation-' + Date.now(), { targetProcessSeen, nativeBindFailure, errorLogRotated,
      targetStillRunningWithoutOwnListener, fixtureHolding: held.includes('PORT_FIXTURE_HOLDING_19095'),
      id: failure.activeJob.id, status: failure.activeJob.status, message: failure.activeJob.message });
    if ((!targetProcessSeen && !targetStillRunningWithoutOwnListener)
        || !held.includes('PORT_FIXTURE_HOLDING_19095') || failure.activeJob.status !== 'FAILED'
        || !failure.activeJob.stages.some(stage => stage.key === 'START' && stage.status === 'FAILED')
        || (!nativeBindFailure
          && !/端口|监听|目标进程/.test(failure.activeJob.message)))
      throw new Error('Port-conflict failure was not proven by native startup and terminal state');
    if (hash(jar) !== targetHash || hash(jar) === originalHash)
      throw new Error('Failed interface task automatically restored or lost the selected version');
    console.log('PASS native target process plus foreign listener cannot prove readiness, no automatic rollback');
  } finally {
    ssh('sh /opt/lab/interface-port-conflict.sh disarm');
    await request('api/packages/interface/settings', 'PUT', settings);
    const current = await request('api/packages');
    if (current.activeJob?.status === 'RUNNING') throw new Error('Interface remains running; preserved protection JAR requires follow-up');
    const restore = current.records.find(record => record.kind === 'INTERFACE' && record.packagePath
      && hash(record.packagePath) === originalHash);
    if (!restore) throw new Error('Original interface backup unavailable; protection JAR retained');
    await request(`api/packages/records/${restore.id}/rollback`, 'POST', { kind: 'INTERFACE' });
    recovery = await waitJob('interface-port-explicit-recovery');
    if (recovery.activeJob.status !== 'SUCCEEDED' || hash(jar) !== originalHash || hash(configFile) !== originalConfigHash)
      throw new Error('Explicit interface recovery did not restore original running package and external configuration');
    ssh(`curl -fsS --max-time 10 '${settings.healthUrl}'`);
    if (ssh("pgrep -f '^/opt/java/temurin8/bin/java .*org.apache.catalina.startup.Bootstrap start$'") !== tomcat
        || ssh('pgrep -x dmserver') !== databaseProcess
        || ssh(`ps -p ${databaseProcess} -o lstart=`) !== databaseStarted)
      throw new Error('Unrelated Tomcat or DM process changed');
    console.log('PASS explicit interface B recovery, health, unchanged config and unrelated services');
  }
  value = { failure: failure?.activeJob, recovery: recovery?.activeJob, originalHash, originalConfigHash,
    protection, targetProcessSeen, healthWasDeliberatelyNotConfigured: true };
} else if (action === 'war-startup-failure') {
  const sshArgs = ['-i', path.join(lab, 'acceptance-ssh-20261015'), '-p', '2240', '-o', 'BatchMode=yes', 'root@127.0.0.1'];
  const ssh = command => execFileSync('ssh', [...sshArgs, command], { encoding: 'utf8', timeout: 120000 }).trim();
  const currentWar = '/opt/apache-tomcat-9.0.31/webapps/longshine.war';
  const hash = file => {
    if (!/^\/opt\/(?:apache-tomcat-9\.0\.31\/webapps\/longshine\.war|hr3\/toolkit-work\/package-upgrade\/versions\/war\/[A-Za-z0-9_.-]+)$/.test(file)) throw new Error('Unexpected WAR fixture path');
    return ssh(`sha256sum '${file}'`).split(/\s+/)[0];
  };
  async function waitPackage(name) {
    let previous = '';
    for (let n = 0; n < 120; n++) {
      if (n > 0 && n % 50 === 0) await refreshLabSession();
      const view = await request('api/packages');
      await save(name, view);
      const job = view.activeJob;
      const signature = JSON.stringify({ id: job?.id, status: job?.status, stages: job?.stages?.map(stage => stage.key + ':' + stage.status) });
      if (signature !== previous) console.log(signature);
      previous = signature;
      if (job && job.status !== 'RUNNING') return view;
      await new Promise(resolve => setTimeout(resolve, 10000));
    }
    throw new Error('WAR failure/recovery observation window exhausted');
  }
  const before = await request('api/packages');
  if (before.activeJob?.status === 'RUNNING') throw new Error('Another package operation is active');
  const previousIds = new Set(before.records.map(record => record.id));
  const source = before.records.find(record => record.kind === 'WAR' && record.operation === 'BASELINE' && record.packagePath);
  if (!source) throw new Error('Missing retained WAR baseline');
  const beforeHash = hash(currentWar), targetHash = hash(source.packagePath);
  let failure, unexpected;
  try {
    ssh('sh /opt/lab/application-startup-fault.sh arm');
    await request(`api/packages/records/${source.id}/rollback`, 'POST', { kind: 'WAR' });
    failure = await waitPackage('war-startup-failure');
    if (failure.activeJob.status !== 'FAILED') throw new Error('Bad database configuration was accepted as healthy');
    if (hash(currentWar) !== targetHash) throw new Error('Failed operation silently changed the deployed WAR');
    const log = await fetch(base + `api/packages/records/${failure.activeJob.id}/log`, { headers });
    if (!log.ok) throw new Error('Missing complete failure log');
    await fs.writeFile(path.join(out, 'war-startup-failure.log'), Buffer.from(await log.arrayBuffer()));
  } catch (error) { unexpected = error; }
  finally { ssh('sh /opt/lab/application-startup-fault.sh restore'); }
  await refreshLabSession();
  await new Promise(resolve => setTimeout(resolve, 1000));
  const retained = await request('api/packages');
  const baseline = retained.records.find(record => record.kind === 'WAR' && record.operation === 'BASELINE'
    && record.packagePath && !previousIds.has(record.id) && hash(record.packagePath) === beforeHash);
  if (!baseline) throw new Error('Failure did not retain the previous working WAR; configuration has been restored');
  await request(`api/packages/records/${baseline.id}/rollback`, 'POST', { kind: 'WAR' });
  const restored = await waitPackage('war-failure-explicit-recovery');
  if (restored.activeJob.status !== 'SUCCEEDED' || hash(currentWar) !== beforeHash) throw new Error('Explicit recovery failed');
  if (unexpected) throw unexpected;
  const probe = await fetch('http://127.0.0.1:18094/longshine/api/Com/GetCustTag');
  const body = await probe.text();
  await fs.writeFile(path.join(out, 'war-failure-recovery-probe.txt'), body);
  if (probe.status !== 200) throw new Error('Independent HR response probe failed after recovery');
  value = { failureJob: failure.activeJob.id, recoveryJob: restored.activeJob.id, noAutomaticRollback: true,
    previousWarSha256: beforeHash, failedWarSha256: targetHash, restoredWarSha256: hash(currentWar), probeStatus: probe.status };
} else if (action === 'clob-suite') {
  const cases = [];
  await request('api/database/terminal/connect', 'POST', { temporary: false, username: '', password: '' });
  try {
    const first = await request('api/database/terminal/execute', 'POST', {
      sql: 'SELECT CONTENT FROM HR_TOOLKIT_CLOB_ACCEPT_20261015', pageSize: 50 });
    const preview = first.result.rows[0][0];
    if (!preview.includes('预览截断') || preview.length > 4200 || !preview.startsWith('中文')) throw new Error('Unbounded CLOB preview');
    cases.push({ name: '600000-character-clob-bounded-preview', passed: true, previewCharacters: preview.length });
    const exportResult = await fetch(base + 'api/database/terminal/export', { method: 'POST', headers,
      body: JSON.stringify({ sql: 'SELECT CONTENT FROM HR_TOOLKIT_CLOB_ACCEPT_20261015', name: 'unrepresentable-clob' }) });
    const error = await exportResult.text();
    if (exportResult.ok || !error.includes('32767')) throw new Error('Invalid Excel cell was silently accepted');
    cases.push({ name: 'oversized-excel-cell-explicit-rejection', passed: true, status: exportResult.status });
    const workbook = await fetch(base + 'api/database/terminal/export', { method: 'POST', headers,
      body: JSON.stringify({ sql: 'SELECT SUBSTR(CONTENT,1,30000) FROM HR_TOOLKIT_CLOB_ACCEPT_20261015', name: 'valid-clob' }) });
    if (!workbook.ok) throw new Error('Valid CLOB Excel export failed');
    await fs.writeFile(path.join(out, 'clob-30000-characters.xlsx'), Buffer.from(await workbook.arrayBuffer()));
    cases.push({ name: '30000-character-clob-full-excel', passed: true });
    const repeated = await request('api/database/terminal/execute', 'POST', {
      sql: 'SELECT CONTENT FROM HR_TOOLKIT_CLOB_ACCEPT_20261015 CROSS JOIN (SELECT LEVEL N FROM DUAL CONNECT BY LEVEL<=1500)', pageSize: 200 });
    let rejected = false;
    for (let page = 2; page <= 10; page++) {
      const response = await fetch(base + `api/database/terminal/results/${repeated.result.id}?page=${page}`, { headers });
      if (!response.ok) {
        const error = await response.text();
        if (!error.includes('预览缓存')) throw new Error('Unexpected paging error: ' + error);
        rejected = true; break;
      }
      await response.arrayBuffer();
    }
    if (!rejected) throw new Error('Unbounded CLOB page cache');
    cases.push({ name: 'clob-page-cache-budget', passed: true });
    value = { cases };
    await save('clob-suite', value);
  } finally { await request('api/database/terminal/disconnect', 'POST', {}); }
} else if (action === 'observe-auto-recovery') {
  for (let n = 0; n < 90; n++) {
    const current = await request('api/database/backup');
    const records = current.records.filter(record => record.kind === 'SCHEMA_AUTO' && record.startedAt >= args[0]);
    await save('automatic-retry-recovery', { records, running: current.running, settings: current.settings });
    if (records.length >= 2 && !current.running) {
      const notifications = await request('api/notifications');
      await save('automatic-retry-recovery-notifications', notifications);
      if (records.length > 3 || records.filter(record => record.status === 'SUCCEEDED' && record.sizeBytes > 0).length !== 1
          || records.filter(record => record.status === 'FAILED').length !== records.length - 1)
        throw new Error('Recovery attempts did not produce failed attempts followed by one complete backup');
      if (!notifications.events.some(event => event.resourceKey === 'DB_BACKUP_RECOVERED' && event.severity === 'REMINDER'))
        throw new Error('Missing recovery reminder');
      if (notifications.events.some(event => event.resourceKey === 'DB_BACKUP' && event.state.startsWith('ACTIVE')))
        throw new Error('Old failure warning is still active');
      const s = current.settings;
      await request('api/database/backup/schedule', 'PUT', { enabled: false, cycle: s.cycle, weekday: s.weekday,
        hour: s.hour, retentionCopies: s.retentionCopies, retentionDays: s.retentionDays, fileVersion: s.fileVersion });
      value = { passed: true, recordIds: records.map(record => record.id) };
      break;
    }
    await new Promise(resolve => setTimeout(resolve, 10000));
  }
  if (!value) throw new Error('Recovery observation timed out');
} else if (action === 'automatic-backup-retry') {
  const failAll = args[0] === 'all-fail';
  const label = failAll ? 'automatic-three-failures' : 'automatic-retry-recovery';
  const sshArgs = ['-i', path.join(lab, 'acceptance-ssh-20261015'), '-p', '2240', '-o', 'BatchMode=yes', 'root@127.0.0.1'];
  const ssh = command => execFileSync('ssh', [...sshArgs, command], { encoding: 'utf8' }).trim();
  const before = await request('api/database/backup');
  if (!before.available || before.running) throw new Error('Backup environment unavailable or busy');
  const previousIds = new Set(before.records.map(record => record.id));
  const epoch = Number(ssh('date -u +%s'));
  const due = (Math.floor(epoch / 3600) + 1) * 3600;
  const hour = Number(ssh(`date -d @${due} +%H`));
  const schedule = { enabled: true, cycle: 'DAILY', weekday: 1, hour, retentionCopies: 2, retentionDays: 7, fileVersion: '' };
  await request('api/database/backup/schedule', 'PUT', schedule);
  const fault = spawn('ssh', [...sshArgs, `sh /opt/lab/dexp-fault-window.sh ${failAll ? 700 : 60}`], { stdio: ['ignore', 'pipe', 'pipe'] });
  const restored = new Promise((resolve, reject) => {
    fault.once('exit', code => code === 0 ? resolve() : reject(new Error('Fault window exited ' + code)));
    fault.once('error', reject);
  });
  restored.catch(() => {});
  let faultText = '';
  await new Promise((resolve, reject) => {
    fault.stdout.on('data', chunk => { faultText += chunk; if (faultText.includes('DEXP_FAULT_ARMED')) resolve(); });
    fault.once('exit', code => reject(new Error('Fault window ended before arming: ' + code)));
    fault.once('error', reject);
  });
  try {
    ssh(`date -u -s @${due - 1} >/dev/null`);
    await refreshLabSession();
    let blockedManual = false;
    const deadline = Date.now() + (failAll ? 900000 : 720000);
    let last = '';
    while (Date.now() < deadline) {
      const current = await request('api/database/backup');
      const records = current.records.filter(record => !previousIds.has(record.id) && record.kind === 'SCHEMA_AUTO');
      const status = JSON.stringify(records.map(record => ({ id: record.id, status: record.status, size: record.sizeBytes })));
      if (status !== last) console.log(label + ' ' + status);
      last = status;
      if (records.some(record => record.status === 'FAILED') && current.running && !blockedManual) {
        const manual = await fetch(base + 'api/database/backup/schema', { method: 'POST', headers, body: '{}' });
        if (manual.ok) throw new Error('Manual backup was allowed during automatic retry');
        blockedManual = true;
        console.log('PASS manual-backup-blocked-during-retry');
      }
      await save(label, { records, blockedManual, running: current.running, settings: current.settings });
      if (records.length && !current.running) {
        const notifications = await request('api/notifications');
        await save(label + '-notifications', notifications);
        if (failAll) {
          if (records.length !== 3 || records.some(record => record.status !== 'FAILED')) throw new Error('Expected three failed native attempts');
          if (!notifications.events.some(event => event.resourceKey === 'DB_BACKUP' && event.severity === 'WARNING')) throw new Error('Missing failure warning');
        } else {
          if (records.length !== 2 || records.filter(record => record.status === 'SUCCEEDED' && record.sizeBytes > 0).length !== 1) throw new Error('Expected failed then successful retry');
          if (!notifications.events.some(event => event.resourceKey === 'DB_BACKUP_RECOVERED' && event.severity === 'REMINDER')) throw new Error('Missing retry success reminder');
        }
        if (!blockedManual) throw new Error('Retry exclusion was not observed');
        value = { passed: true, records: records.map(record => ({ id: record.id, status: record.status, bytes: record.sizeBytes })), blockedManual };
        break;
      }
      await new Promise(resolve => setTimeout(resolve, 10000));
    }
    if (!value) throw new Error('Automatic backup acceptance timed out');
  } finally {
    await restored;
    await request('api/database/backup/schedule', 'PUT', { ...schedule, enabled: false });
    if (ssh('test -x /opt/dmdbms/bin/dexp && echo RESTORED') !== 'RESTORED') throw new Error('Native dexp was not restored');
  }
} else if (action === 'log-suite') {
  const cases = [];
  const fixture = action => execFileSync('ssh', ['-i', path.join(lab, 'acceptance-ssh-20261015'), '-p', '2240',
    '-o', 'BatchMode=yes', 'root@127.0.0.1',
    `su -s /bin/sh appuser -c "/opt/java/temurin8/bin/java -cp /opt/lab LogFixtures ${action}"`], { encoding: 'utf8' });
  const check = async (name, execute, verify) => {
    const result = await execute();
    const passed = Boolean(verify(result));
    cases.push({ name, passed, result });
    await save('log-suite', cases);
    console.log(`${passed ? 'PASS' : 'FAIL'} ${name}`);
    return result;
  };
  fixture('prepare');
  const source = await request('api/logs/custom/validate', 'POST', { path: '/home/appuser/hr-toolkit-stream-20261015.log' });
  const read = (offset, fileKey) => request(`api/logs/chunk?sourceId=${encodeURIComponent(source.id)}&offset=${offset}`
    + (fileKey ? '&fileKey=' + encodeURIComponent(fileKey) : ''));
  const initial = await check('custom-log-initial-unicode', () => read(-1), r => r.content.includes('initial line-0') && r.content.includes('目标中文'));
  fixture('append');
  const appended = await check('append-without-duplicate', () => read(initial.endOffset, initial.fileKey), r => r.content.includes('appended line-0') && !r.content.includes('initial line-0'));
  fixture('rotate');
  const rotated = await check('larger-file-rotation-reset', () => read(appended.endOffset, appended.fileKey), r => r.reset && r.content.includes('new-file line-0'));
  fixture('truncate');
  await check('truncation-reset', () => read(rotated.endOffset, rotated.fileKey), r => r.reset && r.content.includes('truncated line-0'));
  fixture('large');
  const original = await fetch(base + 'api/files/download?path=/home/appuser/hr-toolkit-stream-20261015.log', { headers });
  if (!original.ok) throw new Error('Log fixture readback failed');
  const expected = await original.text();
  await check('unicode-across-chunk-boundaries', async () => {
    let offset = 0, actual = '', key;
    for (let n = 0; n < 20; n++) {
      const chunk = await read(offset, key);
      actual += chunk.content; key = chunk.fileKey; offset = chunk.endOffset;
      if (offset >= chunk.fileSize) break;
    }
    return { matches: actual === expected, actualLength: actual.length, expectedLength: expected.length,
      replacementCharacters: (actual.match(/\uFFFD/g) || []).length };
  }, r => r.matches);
  const app = await check('active-nonstandard-log-protected', () => request('api/logs/cleanup/app/preview', 'POST', { retentionDays: 60 }),
    r => !r.candidates.some(f => f.path.endsWith('/hr-toolkit-acceptance-current.log')));
  if (cases.every(c => c.passed)) {
    if (app.candidates.some(f => !f.path.endsWith('/longshine.error.2000-01-01.9876.log'))) throw new Error('Unexpected real cleanup candidate; do not delete');
    await check('application-log-cleanup', () => request('api/logs/cleanup/app/run', 'POST', { retentionDays: 60, confirmed: true }), r => r.status === 'SUCCEEDED' && r.deletedFiles === 1);
    const tomcat = await request('api/logs/cleanup/tomcat/preview', 'POST', { retentionDays: 60 });
    if (tomcat.candidates.some(f => !f.path.endsWith('/catalina.2000-01-01.log'))) throw new Error('Unexpected Tomcat cleanup candidate; do not delete');
    await check('tomcat-log-cleanup', () => request('api/logs/cleanup/tomcat/run', 'POST', { retentionDays: 60, confirmed: true }), r => r.status === 'SUCCEEDED' && r.deletedFiles === 1);
  }
  value = { cases };
  if (cases.some(c => !c.passed)) throw new Error('Real log acceptance has failures; see log-suite.json');
} else if (action === 'database-upgrade-suite') {
  const bytes = await fs.readFile(path.join(out, 'upgrade-fixture-v2', 'UpdTabSql.db'));
  const upload = await request('api/database/upgrade/upload/init', 'POST', { name: 'UpdTabSql.db', size: bytes.length });
  const chunk = await fetch(base + `api/database/upgrade/upload/${upload.id}/chunk?offset=0`, { method: 'POST',
    headers: { ...headers, 'Content-Type': 'application/octet-stream' }, body: bytes });
  if (!chunk.ok) throw new Error('Upgrade fixture upload failed');
  const inspected = await request(`api/database/upgrade/upload/${upload.id}/complete`, 'POST', {});
  await save('database-upgrade-inspection', inspected);
  if (!inspected.file.valid || inspected.file.scriptCount !== 4) throw new Error('SQLite inspection mismatch');
  for (const mode of ['PREFLIGHT', 'EXECUTE']) {
    await request('api/database/upgrade/start', 'POST', { mode, begin: '2026-10-15 00:00:00', end: '' });
    for (let n = 0; n < 180; n++) {
      value = await request('api/database/upgrade');
      await save('database-upgrade-' + mode.toLowerCase(), value);
      if (value.job?.status !== 'RUNNING') break;
      await new Promise(resolve => setTimeout(resolve, 3000));
    }
    if (value.job?.status !== 'SUCCEEDED') throw new Error(mode + ' failed: ' + value.job?.message);
    if (value.job.candidateScripts !== 3) throw new Error('DM candidate type filtering mismatch');
    if (mode === 'PREFLIGHT') {
      await request('api/database/terminal/connect', 'POST', { temporary: false });
      const before = await request('api/database/terminal/execute', 'POST', {
        sql: "SELECT COUNT(*) FROM USER_TABLES WHERE TABLE_NAME='HR_TOOLKIT_UPD_ACCEPT'", pageSize: 50 });
      await save('database-upgrade-preflight-readback', before);
      if (Number(before.result.rows[0][0]) !== 0) throw new Error('Preflight unexpectedly wrote the fixture table');
      await request('api/database/terminal/disconnect', 'POST', {});
    }
    console.log('PASS real UpdTab Runner ' + mode);
  }
  await request('api/database/terminal/connect', 'POST', { temporary: false });
  const after = await request('api/database/terminal/execute', 'POST', { sql: 'SELECT ID,NOTE FROM HR_TOOLKIT_UPD_ACCEPT', pageSize: 50 });
  await save('database-upgrade-execute-readback', after);
  await request('api/database/terminal/disconnect', 'POST', {});
  if (after.result.rows.length !== 1 || after.result.rows[0][1] !== '升级完成') throw new Error('Executed SQL readback mismatch');
  console.log('PASS SQL result readback');
} else if (action === 'download') {
  const response = await fetch(base + args[0], { headers });
  if (!response.ok) throw new Error('Download failed: ' + response.status);
  const target = path.join(out, path.basename(args[1]));
  const handle = await fs.open(target, 'w');
  const digest = crypto.createHash('sha256');
  let size = 0;
  try {
    for await (const bytes of response.body) {
      let written = 0;
      while (written < bytes.length) written += (await handle.write(bytes, written, bytes.length - written)).bytesWritten;
      digest.update(bytes); size += bytes.length;
    }
  } finally { await handle.close(); }
  value = { target, size, sha256: digest.digest('hex') };
  console.log(JSON.stringify(value));
} else if (action === 'sql') {
  await request('api/database/terminal/connect', 'POST', { temporary: false });
  value = await request('api/database/terminal/execute', 'POST', { sql: args[0], pageSize: 50 });
  await save('sql-latest', value);
  await request('api/database/terminal/disconnect', 'POST', {});
  console.log(JSON.stringify(value.result));
} else if (action === 'database-object-suite') {
  const cases = [];
  const sql = text => request('api/database/terminal/execute', 'POST', { sql: text, pageSize: 50 });
  const check = async (name, execute, verify) => {
    const result = await execute();
    const passed = Boolean(verify(result));
    cases.push({ name, passed, result });
    await save('database-object-suite', cases);
    console.log(`${passed ? 'PASS' : 'FAIL'} ${name}`);
    if (!passed) throw new Error('Database object acceptance failed: ' + name);
    return result;
  };
  await request('api/database/terminal/connect', 'POST', { temporary: false, username: '', password: '' });
  await check('create-function', () => sql('CREATE OR REPLACE FUNCTION HR_TOOLKIT_ACCEPT_FN(P_ID INT) RETURN INT AS\nBEGIN\nRETURN P_ID+1;\nEND;\n/'), r => r.result.status !== 'FAILED');
  await check('execute-function', () => sql('SELECT HR_TOOLKIT_ACCEPT_FN(41) FROM DUAL'), r => Number(r.result.rows[0][0]) === 42);
  await check('compile-function', () => sql('ALTER FUNCTION HR_TOOLKIT_ACCEPT_FN COMPILE'), r => r.result.status !== 'FAILED');
  await check('create-procedure', () => sql('CREATE OR REPLACE PROCEDURE HR_TOOLKIT_ACCEPT_PROC AS\nBEGIN\nNULL;\nEND;\n/'), r => r.result.status !== 'FAILED');
  await check('procedure-definition', () => request('api/database/terminal/definition?kind=PROCEDURE&name=HR_TOOLKIT_ACCEPT_PROC'), r => /HR_TOOLKIT_ACCEPT_PROC/i.test(r.definition) && /BEGIN/i.test(r.definition));
  await check('function-definition', () => request('api/database/terminal/definition?kind=FUNCTION&name=HR_TOOLKIT_ACCEPT_FN'), r => /RETURN/i.test(r.definition));
  await check('create-trigger', () => sql('CREATE OR REPLACE TRIGGER HR_TOOLKIT_ACCEPT_TRIG BEFORE UPDATE ON HR_TOOLKIT_ACCEPT_20261015 FOR EACH ROW\nBEGIN\nNULL;\nEND;\n/'), r => r.result.status !== 'FAILED');
  await check('trigger-definition', () => request('api/database/terminal/definition?kind=TRIGGER&name=HR_TOOLKIT_ACCEPT_TRIG'), r => /HR_TOOLKIT_ACCEPT_TRIG/i.test(r.definition));
  const clobSql = "SELECT TEXT FROM ALL_SOURCE WHERE OWNER='GD' AND NAME='HR_TOOLKIT_ACCEPT_FN'";
  await check('native-clob-query-text', () => sql(clobSql), r => /RETURN/i.test(r.result.rows[0][0]) && !/DmdbNClob@/.test(r.result.rows[0][0]));
  const exported = await fetch(base + 'api/database/terminal/export', { method: 'POST', headers,
    body: JSON.stringify({ sql: clobSql, name: 'native-clob-result' }) });
  if (!exported.ok) throw new Error('CLOB Excel export failed');
  await fs.writeFile(path.join(out, 'native-clob-result.xlsx'), Buffer.from(await exported.arrayBuffer()));
  await check('filtered-current-schema-tree', () => request('api/database/terminal/objects?q=HR_TOOLKIT_ACCEPT'),
    r => r.schema === 'GD' && r.groups.some(g => g.items.some(i => i.name === 'HR_TOOLKIT_ACCEPT_FN')));
  await check('invalid-native-compile-error', () => sql('CREATE OR REPLACE FUNCTION HR_TOOLKIT_ACCEPT_BAD RETURN INT AS\nBEGIN\nRETURN HR_TOOLKIT_UNDEFINED_IDENTIFIER;\nEND;\n/'), r => r.result.status === 'FAILED' && r.result.errorCode !== 0 && r.result.message);
  await sql('DROP FUNCTION HR_TOOLKIT_ACCEPT_BAD');
  await request('api/database/terminal/disconnect', 'POST', {});
  value = { cases };
} else if (action === 'database-cancel-suite') {
  const alternateWindow = 'standalone-lab-cancel-second';
  const unlocked = await request('api/security/unlock', 'POST', { windowId: alternateWindow, password });
  const alternate = { ...headers, 'X-Browser-Window-Id': alternateWindow, 'X-Unlock-Token': unlocked.unlockToken };
  const sql = (text, h = headers) => request('api/database/terminal/execute', 'POST', { sql: text, pageSize: 50 }, h);
  let pending;
  try {
    await request('api/database/terminal/connect', 'POST', { temporary: false }, headers);
    await request('api/database/terminal/connect', 'POST', { temporary: false }, alternate);
    await request('api/database/terminal/transaction', 'POST', { autoCommit: false }, headers);
    await request('api/database/terminal/transaction', 'POST', { autoCommit: false }, alternate);
    await sql("UPDATE HR_TOOLKIT_ACCEPT_20261015 SET NOTE='lock-owner' WHERE ID=2");
    let finished = false;
    pending = sql("UPDATE HR_TOOLKIT_ACCEPT_20261015 SET NOTE='lock-waiter' WHERE ID=2", alternate).then(v => { finished = true; return v; });
    await new Promise(resolve => setTimeout(resolve, 2000));
    if (finished) throw new Error('Lock waiter did not block; cancellation fixture invalid');
    const cancel = await request('api/database/terminal/cancel', 'POST', {}, alternate);
    const result = await Promise.race([pending, new Promise((_, reject) => setTimeout(() => reject(new Error('JDBC cancellation did not finish before lock release')), 30000))]);
    value = { cancel, result, passed: result.result.status === 'CANCELED' || result.result.status === 'FAILED' };
    await save('database-cancel-suite', value);
    if (!value.passed) throw new Error('Cancellation was reported as successful SQL');
    console.log('PASS blocked SQL canceled before releasing owner lock');
  } finally {
    await request('api/database/terminal/rollback', 'POST', {}, headers).catch(() => {});
    if (pending) await pending.catch(() => {});
    await request('api/database/terminal/rollback', 'POST', {}, alternate).catch(() => {});
    await request('api/database/terminal/disconnect', 'POST', {}, headers).catch(() => {});
    await request('api/database/terminal/disconnect', 'POST', {}, alternate).catch(() => {});
  }
} else if (action === 'file-suite') {
  const directory = '/home/appuser';
  const cases = [];
  const check = async (name, fn) => {
    const result = await fn();
    if (!result) throw new Error('Real file acceptance failed: ' + name);
    cases.push({ name, passed: true });
    await save('file-suite', cases);
    console.log('PASS ' + name);
  };
  const rejected = async (route, method = 'GET', data) => {
    const response = await fetch(base + route, { method, headers,
      ...(data === undefined ? {} : { body: JSON.stringify(data) }) });
    return !response.ok;
  };
  const uploadBytes = async (name, total, chunk) => {
    const upload = await request('api/files/upload/init', 'POST', { directory, name, size: total, overwrite: true });
    const digest = crypto.createHash('sha256');
    try {
      for (let offset = 0; offset < total;) {
        const bytes = chunk.subarray(0, Math.min(chunk.length, total - offset));
        const response = await fetch(base + `api/files/upload/${upload.id}/chunk?offset=${offset}`,
          { method: 'POST', headers: { ...headers, 'Content-Type': 'application/octet-stream' }, body: bytes });
        if (!response.ok) throw new Error(`Upload chunk ${response.status}: ${await response.text()}`);
        digest.update(bytes);
        offset += bytes.length;
        if (total > 100 * 1024 * 1024 && offset % (128 * 1024 * 1024) === 0) console.log(`FILE ${offset}/${total}`);
      }
      await request(`api/files/upload/${upload.id}/complete`, 'POST', {});
      return digest.digest('hex');
    } catch (error) {
      await request(`api/files/upload/${upload.id}/cancel`, 'POST', {}).catch(() => {});
      throw error;
    }
  };
  const downloadHash = async name => {
    const response = await fetch(base + `api/files/download?path=${encodeURIComponent(directory + '/' + name)}`, { headers });
    if (!response.ok) throw new Error('Download failed: ' + response.status);
    const digest = crypto.createHash('sha256');
    let size = 0;
    for await (const bytes of response.body) { digest.update(bytes); size += bytes.length; }
    return { size, hash: digest.digest('hex') };
  };
  await check('appuser-root-directory-denied', () => rejected('api/files?path=/root'));
  await check('folder-download-denied', () => rejected('api/files/download?path=/home/appuser'));
  await check('over-1.5GiB-rejected', () => rejected('api/files/upload/init', 'POST',
    { directory, name: 'too-large.bin', size: 1610612737, overwrite: true }));
  const text = Buffer.from('中文文件传输验收\nsecond line\n');
  const name = 'hr-toolkit-file-20261015.txt';
  const expected = await uploadBytes(name, text.length, text);
  await check('unicode-preview', async () => (await request('api/files/preview?path=' + encodeURIComponent(directory + '/' + name))).content.includes('中文文件传输验收'));
  await check('download-sha256', async () => (await downloadHash(name)).hash === expected);
  const renamed = `hr-toolkit-renamed-${Date.now()}.txt`;
  await request('api/files/rename', 'POST', { path: directory + '/' + name, newName: renamed });
  await check('rename-and-search', async () => (await request(`api/files/search?path=${directory}&query=hr-toolkit-renamed&recursive=true`)).results.some(r => r.name === renamed));
  const canceled = await request('api/files/upload/init', 'POST', { directory, name: 'hr-toolkit-canceled.bin', size: 10485760, overwrite: true });
  const partial = await fetch(base + `api/files/upload/${canceled.id}/chunk?offset=0`, { method: 'POST',
    headers: { ...headers, 'Content-Type': 'application/octet-stream' }, body: Buffer.alloc(1024 * 1024, 65) });
  if (!partial.ok) throw new Error('Partial upload failed');
  await request(`api/files/upload/${canceled.id}/cancel`, 'POST', {});
  await check('canceled-residue-removed', async () => !(await request(`api/files?path=${directory}`)).entries.some(e => e.name === `.hr-upload-${canceled.id}.part` || e.name === 'hr-toolkit-canceled.bin'));
  await uploadBytes('hr-toolkit-preview-21MiB.txt', 21 * 1024 * 1024, Buffer.alloc(1024 * 1024, 65));
  await check('21MiB-preview-rejected', () => rejected('api/files/preview?path=' + directory + '/hr-toolkit-preview-21MiB.txt'));
  if (process.env.LAB_LARGE_FILE === '1') {
    const largeName = 'hr-toolkit-1.5GiB-20261015.bin';
    const hash = await uploadBytes(largeName, 1610612736, Buffer.alloc(1024 * 1024, 67));
    await check('1.5GiB-upload-download-hash', async () => {
      const actual = await downloadHash(largeName);
      return actual.size === 1610612736 && actual.hash === hash;
    });
  }
  value = { cases };
} else if (action === 'pty-suite') {
  const ticket = await request('api/terminal/ticket', 'POST', {});
  const ws = new WebSocket(base.replace('http:', 'ws:') + `api/terminal/ws?ticket=${encodeURIComponent(ticket.ticket)}&cols=100&rows=30`);
  ws.binaryType = 'arraybuffer';
  let transcript = '';
  const decoder = new TextDecoder();
  ws.addEventListener('message', event => { transcript += typeof event.data === 'string' ? event.data : decoder.decode(event.data, { stream: true }); });
  const waitFor = async (name, predicate) => {
    for (let n = 0; n < 600; n++) {
      if (predicate()) { console.log('PASS ' + name); return; }
      await new Promise(resolve => setTimeout(resolve, 100));
    }
    throw new Error('PTY acceptance timeout: ' + name);
  };
  const send = text => ws.send(Buffer.from(text));
  try {
    await waitFor('websocket-open', () => ws.readyState === WebSocket.OPEN);
    send(`printf '__U%s__\\n' "$(id -un)"\r`);
    await waitFor('appuser-shell', () => transcript.includes('__Uappuser__'));
    ws.send('resize:120x40');
    send(`printf '__S%s__\\n' "$(stty size)"\r`);
    await waitFor('resize-40x120', () => transcript.includes('__S40 120__'));
    send(`read -p 'LAB_INPUT:' answer; printf '__A%s__\\n' "$answer"\r`);
    await new Promise(resolve => setTimeout(resolve, 500));
    send('yes\r');
    await waitFor('interactive-input', () => transcript.includes('__Ayes__'));
    send(`sleep 60; printf '__UNEXPECTED_SLEEP_FINISHED__\\n'\r`);
    await new Promise(resolve => setTimeout(resolve, 500));
    send('\u0003');
    send(`printf '__C%s__\\n' "ready"\r`);
    await waitFor('ctrl-c-returns-shell', () => transcript.includes('__Cready__'));
    send('vi /home/appuser/hr-toolkit-vi-20261015.txt\r');
    await new Promise(resolve => setTimeout(resolve, 1000));
    send('\u001b:%d\ri中文终端编辑验收\nsecond line\u001b:wq\r');
    await new Promise(resolve => setTimeout(resolve, 1000));
    send(`printf '__V%s__\\n' "$(cat /home/appuser/hr-toolkit-vi-20261015.txt)"\r`);
    await waitFor('vi-save-unicode', () => transcript.includes('__V中文终端编辑验收\r\nsecond line__'));
    value = { passed: true, transcript };
  } finally {
    ws.close();
    await save('pty-suite', { transcript });
  }
} else if (action === 'table-restore-suite') {
  const table = 'HR_TOOLKIT_ACCEPT_20261015';
  const cases = [];
  const check = async (name, execute, verify) => {
    const result = await execute();
    const passed = Boolean(verify(result));
    cases.push({ name, passed, result });
    await save('table-restore-suite', cases);
    console.log(`${passed ? 'PASS' : 'FAIL'} ${name}`);
    if (!passed) throw new Error('Real table restore acceptance failed: ' + name);
    return result;
  };
  const sql = text => request('api/database/terminal/execute', 'POST', { sql: text, pageSize: 50 });
  await request('api/database/terminal/connect', 'POST', { temporary: false, username: '', password: '' });
  await check('baseline-124-rows', () => sql(`SELECT COUNT(*) FROM ${table}`), r => Number(r.result.rows[0][0]) === 124);
  await sql(`DELETE FROM ${table} WHERE ID>10`);
  await sql(`UPDATE ${table} SET NOTE='changed-after-backup'`);
  await check('mutated-10-rows', () => sql(`SELECT COUNT(*) FROM ${table}`), r => Number(r.result.rows[0][0]) === 10);
  await request(`api/database/backup/records/${args[0]}/restore`, 'POST', {});
  for (let n = 0; n < 120; n++) {
    value = await request('api/database/backup');
    await save('table-restore-operation', value);
    console.log(JSON.stringify({ status: value.activeJob?.status, stages: value.activeJob?.stages }));
    if (value.activeJob?.status !== 'RUNNING') break;
    await new Promise(resolve => setTimeout(resolve, 5000));
  }
  await check('native-restore-success', async () => value, r => r.activeJob?.status === 'SUCCEEDED');
  await check('restored-124-rows', () => sql(`SELECT COUNT(*) FROM ${table}`), r => Number(r.result.rows[0][0]) === 124);
  await check('restored-committed-value', () => sql(`SELECT NOTE FROM ${table} WHERE ID=1`), r => r.result.rows[0][0] === '已提交');
  await check('protection-backup-present', () => request('api/database/backup'),
    r => r.records.some(v => v.kind === 'TABLE_PROTECTION' && v.status === 'SUCCEEDED' && v.sizeBytes > 0));
  await request('api/database/terminal/disconnect', 'POST', {});
  value = { cases, table };
} else if (action === 'database-repage-suite') {
  const table = 'HR_TOOLKIT_ACCEPT_20261015';
  await request('api/database/terminal/connect', 'POST', { temporary: false });
  const sql = text => request('api/database/terminal/execute', 'POST', { sql: text, pageSize: 50 });
  const original = await sql(`SELECT NOTE FROM ${table} WHERE ID=1`);
  const originalNote = original.result.rows[0][0];
  const cases = [];
  try {
    await request('api/database/terminal/transaction', 'POST', { autoCommit: false });
    const first = await sql(`UPDATE ${table} SET NOTE=NOTE||'R' WHERE ID=1; SELECT ID,NOTE FROM ${table} ORDER BY ID`);
    const id = first.result.id;
    if (first.result.rows[0][1] !== originalNote + 'R' || first.result.statementCount !== 2)
      throw new Error('Transactional repagination fixture did not execute once');
    for (const [size, page, rows, firstId, more] of [[100,1,100,1,true],[100,2,24,101,false],
        [200,1,124,1,false],[50,3,24,101,false],[50,1,50,1,true]]) {
      const view = await request(`api/database/terminal/results/${id}?page=${page}&pageSize=${size}`);
      const result = view.result;
      if (result.id !== id || result.pageSize !== size || result.page !== page || result.rows.length !== rows
          || Number(result.rows[0][0]) !== firstId || result.hasMore !== more
          || (page === 1 && result.rows[0][1] !== originalNote + 'R'))
        throw new Error('Existing-result repagination changed the query or replayed the batch');
      cases.push({ size, page, rows, firstId, sameResultId: true, hasMore: more });
    }
    const bad = await fetch(base + `api/database/terminal/results/${id}?page=1&pageSize=51`, { headers });
    if (bad.status !== 400) throw new Error('Invalid existing-result page size was accepted');
    cases.push({ invalidPageSizeStatus: bad.status });
    await request('api/database/terminal/rollback', 'POST', {});
    const restored = await sql(`SELECT NOTE FROM ${table} WHERE ID=1`);
    if (restored.result.rows[0][0] !== originalNote) throw new Error('Repagination transaction was not restored');
    console.log('PASS native DM same-result 50/100/200 repagination without batch replay, then rollback');
    value = { cases, transactionRestored: true };
  } finally {
    await request('api/database/terminal/rollback', 'POST', {}).catch(() => {});
    await request('api/database/terminal/disconnect', 'POST', {}).catch(() => {});
  }
} else if (action === 'database-suite') {
  const table = 'HR_TOOLKIT_ACCEPT_20261015';
  const cases = [];
  const check = async (name, execute, verify) => {
    const result = await execute();
    const passed = Boolean(verify(result));
    cases.push({ name, passed, result });
    await save('database-suite', cases);
    console.log(`${passed ? 'PASS' : 'FAIL'} ${name}`);
    if (!passed) throw new Error('Real database acceptance failed: ' + name);
    return result;
  };
  const sql = text => request('api/database/terminal/execute', 'POST', { sql: text, pageSize: 50 });
  await check('configured-connect', () => request('api/database/terminal/connect', 'POST',
    { temporary: false, username: '', password: '' }), r => r.connection.connected && r.connection.mode === 'GD');
  await sql(`DROP TABLE ${table}`);
  await check('create-isolated-table', () => sql(`CREATE TABLE ${table}(ID INT PRIMARY KEY, NOTE VARCHAR(100))`),
    r => r.result.status !== 'FAILED');
  await check('insert-123-unicode-rows', () => sql(`INSERT INTO ${table} SELECT LEVEL, '中文测试' FROM DUAL CONNECT BY LEVEL<=123`),
    r => r.result.updateCount === 123);
  const query = await check('bounded-first-page', () => sql(`SELECT ID,NOTE FROM ${table} ORDER BY ID`),
    r => r.result.rows.length === 50 && r.result.hasMore && r.result.rows[0][1] === '中文测试');
  await check('third-page', () => request(`api/database/terminal/results/${query.result.id}?page=3`),
    r => r.result.rows.length === 23 && !r.result.hasMore && Number(r.result.rows[0][0]) === 101);
  await check('manual-commit-mode', () => request('api/database/terminal/transaction', 'POST', { autoCommit: false }),
    r => !r.connection.autoCommit);
  await check('transaction-dirty', () => sql(`UPDATE ${table} SET NOTE='待回滚' WHERE ID=1`), r => r.connection.transactionDirty);
  await request('api/database/terminal/rollback', 'POST', {});
  await check('rollback-readback', () => sql(`SELECT NOTE FROM ${table} WHERE ID=1`), r => r.result.rows[0][0] === '中文测试');
  await sql(`UPDATE ${table} SET NOTE='已提交' WHERE ID=1`);
  await request('api/database/terminal/commit', 'POST', {});
  await check('commit-readback', () => sql(`SELECT NOTE FROM ${table} WHERE ID=1`), r => r.result.rows[0][0] === '已提交');
  await request('api/database/terminal/transaction', 'POST', { autoCommit: true });
  await check('batch-stops-on-error', () => sql(`INSERT INTO ${table} VALUES(124,'before'); SELECT * FROM HR_TOOLKIT_NO_SUCH_TABLE; INSERT INTO ${table} VALUES(125,'after');`),
    r => r.result.status === 'FAILED' && r.result.statementIndex === 2 && r.result.errorCode !== 0);
  await check('batch-stop-readback', () => sql(`SELECT ID FROM ${table} WHERE ID>=124 ORDER BY ID`),
    r => r.result.rows.length === 1 && Number(r.result.rows[0][0]) === 124);
  const response = await fetch(base + 'api/database/terminal/export', { method: 'POST', headers,
    body: JSON.stringify({ sql: `SELECT ID,NOTE FROM ${table} ORDER BY ID`, name: 'acceptance-full-result' }) });
  if (!response.ok) throw new Error('Excel export failed: ' + response.status);
  const workbook = Buffer.from(await response.arrayBuffer());
  await fs.writeFile(path.join(out, 'database-full-result.xlsx'), workbook);
  cases.push({ name: 'full-excel-download', passed: workbook.subarray(0, 2).toString() === 'PK', bytes: workbook.length,
    note: 'XML row-count verification must be performed separately.' });
  await request('api/database/terminal/disconnect', 'POST', {});
  value = { cases, table };
} else { throw new Error('Unknown acceptance action'); }
await save(`${action}-${Date.now()}`, value);
const job = value.activeJob || value.operation || value.job;
console.log(JSON.stringify(job ? { id: job.id, status: job.status, message: job.message }
  : { resultKeys: Object.keys(value), saved: out }));
