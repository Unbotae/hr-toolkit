import fs from 'node:fs/promises';
import crypto from 'node:crypto';
import { execFileSync } from 'node:child_process';

const base = 'http://127.0.0.1:18195/hr-toolkit/';
const password = crypto.createHash('sha256').update(await fs.readFile('E:/hr-toolkit-lab/acceptance-ssh-20261015')).digest('base64url');
const action = process.argv[2];
const output = `E:/hr-toolkit-lab/results-20261015/aux-${action}-${Date.now()}.json`;
const ensure = (value, message) => { if (!value) throw new Error(message); };
let headers = {};
const cases = [];
async function raw(route, method = 'GET', body) {
  return fetch(base + route, { method, headers: { ...headers, 'Content-Type': 'application/json' },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(60000) });
}
async function json(route, method, body) {
  const response = await raw(route, method, body);
  const text = await response.text();
  ensure(response.ok, `${route}: HTTP ${response.status}: ${text.slice(0, 500)}`);
  return JSON.parse(text);
}
async function check(name, operation) {
  const item = { name, status: 'RUNNING' }; cases.push(item);
  try { item.evidence = await operation(); item.status = 'PASS'; console.log(`PASS ${name}`); return item.evidence; }
  catch (error) { item.error = String(error.message); item.status = 'FAIL'; throw error; }
  finally { await fs.writeFile(output, JSON.stringify(cases, null, 2)); }
}
let ready = false;
for (let n = 0; n < 120; n++) {
  try { if ((await raw('api/bootstrap')).ok) { ready = true; break; } } catch { /* Isolated VM cold startup. */ }
  await new Promise(resolve => setTimeout(resolve, 1000));
}
ensure(ready, 'Auxiliary console did not become ready');
const login = await raw('api/auth/login', 'POST', { username: 'admin', password: 'admin' });
ensure(login.ok, 'Auxiliary login rejected');
const session = await login.json();
headers = { Cookie: login.headers.get('set-cookie').split(';')[0], 'X-CSRF-Token': session.csrfToken,
  'X-Browser-Window-Id': 'auxiliary-features' };
const grant = await json('api/security/unlock', 'POST', { windowId: 'auxiliary-features', password });
headers['X-Unlock-Token'] = grant.unlockToken;

if (action === 'safe-reads-pending') {
  const initial = await json('api/init/draft');
  const original = Object.fromEntries(['uploadDirectory', 'backupDirectory', 'packageDirectory', 'injectionDirectory']
    .map(name => [name, initial.paths[name]]));
  try {
    await json('api/settings/initialization/modules/WORKSPACE/verify', 'POST', {
      paths: { ...original, uploadDirectory: '/home/appuser/hr-toolkit-aux/work/pending-safe-read-uploads' } });
    await check('pending-risk-settings-keep-verified-log-viewing-available', async () => {
      const capabilities = await json('api/capabilities');
      const logs = await raw('api/logs/sources');
      const risk = await raw('api/database/terminal/connect', 'POST', { temporary: false });
      await fs.writeFile(output + '.decisions.json', JSON.stringify({ capabilities, logStatus: logs.status, riskStatus: risk.status }, null, 2));
      ensure(capabilities['logs.read'].available && capabilities['host.read'].available && capabilities['metrics.read'].available
        && logs.ok && risk.status === 403 && !capabilities['file.browse'].available,
      'Pending risk configuration blocked verified safe logs or opened a risk entry');
      return { logStatus: logs.status, riskStatus: risk.status, logSourceKeys: Object.keys(await logs.json()) };
    });
  } finally {
    await json('api/settings/initialization/modules/WORKSPACE/verify', 'POST', { paths: original });
    await json('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
    console.log('PASS original workspace verified and confirmed');
  }
} else if (action === 'metrics-retention') {
  const root = '/home/appuser/hr-toolkit-aux/work/metrics';
  const names = async suffix => (await json('api/files?path=' + encodeURIComponent(root + suffix))).entries.map(entry => entry.name);
  await json('api/metrics/refresh', 'POST', {});
  await check('native-collector-removes-expired-resource-files-only', async () => {
    const entries = await names('');
    ensure(!entries.includes('metrics-2001-02-03.jsonl') && entries.includes('metrics-retention-acceptance-keep.jsonl'),
      'Metrics retention deleted an unknown file or retained its expired own-format file');
    return { expiredRemoved: true, unrecognizedNamePreserved: true };
  });
  await json('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
  await check('native-log-usage-retention-is-independent-and-bounded', async () => {
    const entries = await names('/logs');
    ensure(!entries.includes('log-usage-2001-02-03.json') && entries.includes('log-usage-retention-acceptance-keep.json'),
      'Daily log retention deleted an unknown file or retained its expired own-format file');
    const view = await json('api/metrics?range=24h');
    ensure(view.logSeries.length && !view.historyError, 'Daily log usage no longer displays after retention');
    return { expiredRemoved: true, unrecognizedNamePreserved: true, dailyPoints: view.logSeries.length };
  });
} else if (action === 'files-module-denied') {
  const initial = await json('api/init/draft');
  const original = initial.paths.uploadDirectory;
  try {
    await check('files-module-validates-current-input-not-previous-saved-path', async () => {
      const view = await json('api/settings/initialization/modules/FILES/verify', 'POST', {
        paths: { uploadDirectory: '/root/hr-toolkit-denied-acceptance/uploads' } });
      const module = view.modules.find(item => item.key === 'FILES');
      ensure(module?.status === 'FAILED', 'FILES ignored the submitted denied path and reported validation passed');
      return { module, savedUploadDirectory: view.paths.uploadDirectory };
    });
  } finally {
    const view = await json('api/settings/initialization/modules/FILES/verify', 'POST', {
      paths: { uploadDirectory: original } });
    ensure(view.modules.find(item => item.key === 'FILES')?.status === 'PASSED', 'FILES original path did not verify');
    await json('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
    console.log('PASS original FILES path verified and confirmed');
  }
} else if (action === 'module-denied') {
  const initial = await json('api/init/draft');
  const names = ['uploadDirectory', 'backupDirectory', 'packageDirectory', 'injectionDirectory'];
  const original = Object.fromEntries(names.map(name => [name, initial.paths[name]]));
  try {
    await check('appuser-workspace-denial-produces-failed-module-not-http500', async () => {
      const view = await json('api/settings/initialization/modules/WORKSPACE/verify', 'POST', {
        paths: { ...original, uploadDirectory: '/root/hr-toolkit-denied-acceptance/uploads' } });
      const module = view.modules.find(item => item.key === 'WORKSPACE');
      ensure(module?.status === 'FAILED' && module.message, 'Filesystem denial was not recorded as a failed module');
      ensure(!(await json('api/capabilities'))['db.terminal'].available, 'Unconfirmed denied settings enabled database operations');
      return module;
    });
  } finally {
    const restored = await json('api/settings/initialization/modules/WORKSPACE/verify', 'POST', { paths: original });
    ensure(restored.modules.find(item => item.key === 'WORKSPACE')?.status === 'PASSED', 'Original workspace did not verify');
    await json('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
    ensure((await json('api/capabilities'))['db.terminal'].available, 'Original database capability was not restored');
    console.log('PASS original workspace verified and capabilities restored');
  }
} else if (action === 'metrics-alerts') {
  const settings = await json('api/settings/platform');
  await check('strict-resource-ranges-and-native-hardware-values', async () => {
    const views = [];
    for (const [range, duration] of [['60s', 60000], ['1h', 3600000], ['24h', 86400000]]) {
      const view = await json('api/metrics?range=' + range);
      ensure(view.endAt - view.startAt === duration, 'Resource axis shrank to the available data');
      ensure(view.cpuCores === 1 && view.current.memoryTotalBytes > 512 * 1024 * 1024,
        'Auxiliary native hardware values are incorrect');
      ensure(view.cpuSeries.every(point => point.timestamp >= view.startAt && point.timestamp <= view.endAt),
        'CPU series escaped its strict time interval');
      ensure(view.disks.some(disk => disk.mountPoint === '/' && disk.totalBytes > 1024 * 1024 * 1024),
        'Actual root filesystem is absent');
      views.push(view);
    }
    return views;
  });
  const low = { ...settings.thresholds, cpuReminder: 1, cpuWarning: 2,
    memoryReminder: 1, memoryWarning: 2, diskReminder: 1, diskWarning: 2 };
  const find = async () => (await json('api/notifications')).events.filter(event => event.state.startsWith('ACTIVE_'));
  try {
    await json('api/settings/thresholds', 'PUT', low);
    const first = await check('real-samples-trigger-memory-and-root-disk-alerts', async () => {
      await json('api/metrics/refresh', 'POST', {});
      const active = await find();
      ensure(active.some(event => event.resourceKey === 'MEMORY' && event.severity === 'WARNING'), 'No real memory alert');
      ensure(active.some(event => event.resourceKey.startsWith('DISK:') && event.resourceLabel.includes(' · /')
        && event.severity === 'WARNING'), 'No real root disk alert');
      return active;
    });
    await check('repeated-samples-reuse-one-active-event-per-resource', async () => {
      for (let n = 0; n < 3; n++) await json('api/metrics/refresh', 'POST', {});
      const after = await find();
      for (const event of first) ensure(after.filter(item => item.resourceKey === event.resourceKey).length === 1
        && after.find(item => item.resourceKey === event.resourceKey).id === event.id, 'Repeated alert created duplicate events');
      return after.map(event => ({ id: event.id, key: event.resourceKey, severity: event.severity }));
    });
    await check('read-reminder-escalates-in-place-to-unread-warning', async () => {
      await json('api/settings/thresholds', 'PUT', { ...low, memoryWarning: 99 });
      await json('api/metrics/refresh', 'POST', {});
      const reminder = (await find()).find(event => event.resourceKey === 'MEMORY');
      ensure(reminder?.severity === 'REMINDER', 'Memory alert did not downgrade to reminder');
      await json(`api/notifications/${reminder.id}/read`, 'POST', {});
      await json('api/settings/thresholds', 'PUT', low);
      await json('api/metrics/refresh', 'POST', {});
      const warning = (await find()).find(event => event.resourceKey === 'MEMORY');
      ensure(warning.id === reminder.id && warning.severity === 'WARNING' && warning.state === 'ACTIVE_UNREAD',
        'Escalation duplicated the event or failed to make the warning unread');
      return warning;
    });
  } finally {
    await json('api/settings/thresholds', 'PUT', settings.thresholds);
    await json('api/metrics/refresh', 'POST', {});
    console.log('PASS original alert thresholds restored');
  }
} else if (action === 'multisource-drift') {
  const application = '/home/appuser/aux-multisource-application-private.yml';
  const keys = ['WORKSPACE','DATABASE','REDIS','LOGS','MIDDLEWARE','FRONTEND','WAR','INTERFACE','INJECTION','FILES','TERMINAL','BACKUP'];
  const skipped = new Set(['FRONTEND','WAR','INTERFACE','INJECTION','BACKUP']);
  const ssh = mode => execFileSync('ssh', ['-i', 'E:/hr-toolkit-lab/acceptance-ssh-20261015', '-p', '2241',
    '-o', 'BatchMode=yes', 'root@127.0.0.1', `sh /home/appuser/multisource-configuration-fault.sh ${mode}`],
    { encoding: 'utf8', timeout: 60000 });
  const bind = path => json('api/settings/initialization/bind', 'POST', { applicationName: 'MySQL acceptance',
    middlewareType: 'OTHER', databaseType: 'MYSQL', interfaceEnabled: false, path });
  async function verify() {
    for (const key of keys) {
      const view = await json(`api/settings/initialization/modules/${key}/${skipped.has(key) ? 'skip' : 'verify'}`, 'POST', {});
      ensure(view.modules.find(module => module.key === key)?.status === (skipped.has(key) ? 'SKIPPED' : 'PASSED'),
        `Auxiliary module ${key} did not verify`);
    }
    await json('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
  }
  try {
    await check('same-type-multiple-datasources-require-explicit-selection', async () => {
      const bound = await bind(application);
      ensure(bound.detection.databases.length === 2 && !bound.view.bindingVerified,
        'Two MySQL candidates were silently selected');
      const target = bound.detection.databases.find(candidate => candidate.database === 'hr_toolkit_acceptance');
      ensure(target, 'Acceptance datasource was not detected');
      const selected = await json('api/settings/initialization/select', 'POST', { candidateId: target.id });
      ensure(selected.bindingVerified && selected.applicationConfig.databaseName === 'hr_toolkit_acceptance',
        'Explicit datasource choice was not saved');
      await verify();
      await json('api/database/terminal/connect', 'POST', { temporary: false });
      try {
        const query = await json('api/database/terminal/execute', 'POST', { sql: 'SELECT DATABASE()', pageSize: 50 });
        ensure(query.result.rows[0][0] === 'hr_toolkit_acceptance', 'Actual JDBC connection selected the other datasource');
      } finally { await json('api/database/terminal/disconnect', 'POST', {}); }
      return { candidates: bound.detection.databases.map(candidate => ({ id: candidate.id, database: candidate.database,
        sourcePath: candidate.sourcePath })), selectedDatabase: selected.applicationConfig.databaseName };
    });
    await check('database-only-drift-does-not-block-independent-modules', async () => {
      ssh('change');
      const drift = await json('api/settings/configuration/check', 'POST', {});
      const capabilities = await json('api/capabilities');
      ensure(drift.components.find(component => component.key === 'DATABASE')?.status === 'CHANGED', 'Database drift not detected');
      ensure(!capabilities['db.terminal'].available && !capabilities['db.update'].available, 'Changed database remained usable');
      ensure(capabilities['logs.read'].available && capabilities['redis.flushdb'].available
        && capabilities['file.write'].available && capabilities['shell.open'].available,
      'Database-only change blocked unrelated capabilities');
      const refused = await raw('api/settings/configuration/revalidate', 'POST', {});
      ensure(refused.status === 400, 'Unreachable changed datasource was accepted during real revalidation');
      ensure(!(await json('api/capabilities'))['db.update'].available, 'Failed connection validation unlocked database');
      return { drift, capabilities, rejectedRevalidationStatus: refused.status };
    });
    await check('restored-configuration-revalidates-and-resolves-alert', async () => {
      ssh('restore');
      const restored = await json('api/settings/configuration/revalidate', 'POST', {});
      ensure(restored.components.every(component => ['MATCHED','NOT_APPLICABLE'].includes(component.status)),
        'Restored configuration did not match');
      ensure((await json('api/capabilities'))['db.terminal'].available, 'Restored database capability remains blocked');
      const alerts = await json('api/notifications');
      ensure(!alerts.events.some(event => event.resourceKey === 'CONFIG_DRIFT:DATABASE' && event.state.startsWith('ACTIVE_')),
        'Resolved configuration kept an active database drift warning');
      return restored;
    });
  } finally {
    ssh('restore');
    await bind('/home/appuser/aux-mysql-application-private.yml');
    await verify();
    console.log('PASS original MySQL application binding restored through module verification');
  }
} else if (action === 'scheduled-logs') {
  const root = '/home/appuser/hr-toolkit-aux/scheduled-log-acceptance';
  const initial = await json('api/init/draft');
  const rules = await json('api/logs/cleanup');
  const workNames = ['uploadDirectory','backupDirectory','packageDirectory','injectionDirectory'];
  const originalWork = Object.fromEntries(workNames.map(name => [name, initial.paths[name]]));
  const ssh = command => execFileSync('ssh', ['-i', 'E:/hr-toolkit-lab/acceptance-ssh-20261015', '-p', '2241',
    '-o', 'BatchMode=yes', 'root@127.0.0.1', command], { encoding: 'utf8', timeout: 60000 });
  const verify = (key, body) => json(`api/settings/initialization/modules/${key}/verify`, 'POST', body);
  const confirm = () => json('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
  const setRule = (scope, rule) => json(`api/logs/cleanup/${scope}/rule`, 'PUT', rule);
  const rule = (enabled, dailyTime = '00:00') => ({ enabled, dailyTime, retentionDays: 60 });
  const files = async subdir => (await json('api/files?path=' + encodeURIComponent(root + subdir))).entries.map(entry => entry.name);
  const wait = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));
  try {
    await verify('MIDDLEWARE', { middlewareType: 'TOMCAT', paths: { tomcatHome: root + '/tomcat' } });
    await verify('LOGS', { paths: { applicationLogDirectory: root + '/application' } });
    await confirm();
    const now = (await json('api/metrics?range=60s')).endAt;
    const newest = rules.recentRuns.filter(run => run.trigger === 'SCHEDULED').reduce((maximum, run) =>
      Math.max(maximum, Date.parse(run.startedAt)), 0);
    const due = new Date(Math.max(now, newest + 86400000) + 120000);
    due.setUTCSeconds(2, 0);
    const time = due.toISOString().slice(11,16);
    await setRule('tomcat', rule(false));
    await setRule('app', rule(true, time));
    const edited = await verify('WORKSPACE', { paths: { ...originalWork, uploadDirectory: root + '/pending-uploads' } });
    ensure(edited.modules.find(module => module.key === 'WORKSPACE')?.status === 'PASSED', 'Workspace fixture did not verify');
    ensure(!(await json('api/capabilities'))['logs.cleanup.app'].available, 'Unconfirmed workspace did not close write gates');
    ssh(`sh /home/appuser/step-auxiliary-clock.sh advance '${due.toISOString()}'`);
    // New wall-clock time also invalidates login if the fixture advances by a day.
    const response = await raw('api/auth/login', 'POST', { username: 'admin', password: 'admin' });
    ensure(response.ok, 'Clock-test login failed');
    const auth = await response.json();
    headers.Cookie = response.headers.get('set-cookie').split(';')[0]; headers['X-CSRF-Token'] = auth.csrfToken;
    headers['X-Unlock-Token'] = (await json('api/security/unlock', 'POST', { windowId: 'auxiliary-features', password })).unlockToken;
    await check('pending-configuration-does-not-run-scheduled-cleanup', async () => {
      await wait(35000);
      const names = await files('/application/error');
      ensure(names.includes('longshine.error.2001-01-01.0.log'), 'Scheduler deleted a log while configuration was still pending confirmation');
      return { scheduledAt: due.toISOString(), preserved: names };
    });
    await confirm();
    await check('application-schedule-deletes-only-its-expired-archive', async () => {
      const deadline = Date.now() + 90000;
      while (Date.now() < deadline) {
        const names = await files('/application/error');
        if (!names.includes('longshine.error.2001-01-01.0.log')) {
          ensure(names.includes('longshine.error.log') && names.includes('linked.2001-01-01.log'), 'Current log or symlink was removed');
          ensure((await files('/tomcat/logs')).includes('catalina.2001-01-01.log'), 'Disabled Tomcat schedule deleted its archive');
          return { names, runs: (await json('api/logs/cleanup')).recentRuns };
        }
        await wait(2000);
      }
      throw new Error('Enabled application schedule did not execute');
    });
    await setRule('tomcat', rule(true));
    await check('tomcat-schedule-is-independent-and-preserves-catalina-out', async () => {
      const deadline = Date.now() + 90000;
      while (Date.now() < deadline) {
        const names = await files('/tomcat/logs');
        if (!names.includes('catalina.2001-01-01.log')) {
          ensure(names.includes('catalina.out'), 'Scheduler deleted catalina.out');
          ensure((await files('')).includes('outside-preserved.log'), 'Scheduler followed the application log symlink');
          const runs = (await json('api/logs/cleanup')).recentRuns.filter(run => run.trigger === 'SCHEDULED');
          for (const scope of ['app','tomcat']) ensure(runs.some(run => run.scope === scope && run.status === 'SUCCEEDED'), 'Missing successful scheduled record');
          return { names, runs };
        }
        await wait(2000);
      }
      throw new Error('Enabled Tomcat schedule did not execute');
    });
  } finally {
    try {
    // Complete pending changes first so the existing risk-protected rule endpoints remain usable.
    await verify('WORKSPACE', { paths: originalWork });
    await verify('LOGS', { paths: { applicationLogDirectory: initial.applicationConfig.logDirectory } });
    await confirm();
    await json('api/settings/configuration/check', 'POST', {});
    await setRule('app', { ...rules.application, enabled: false });
    await setRule('tomcat', { ...rules.tomcat, enabled: false });
    await verify('MIDDLEWARE', { middlewareType: initial.project.middlewareType,
      paths: { tomcatHome: initial.paths.tomcatHome, tomcatStartupTimeoutSeconds: initial.paths.tomcatStartupTimeoutSeconds } });
    await confirm();
    console.log('PASS original workspace, log directory and middleware restored; test schedules disabled');
    } finally {
      ssh(`sh /home/appuser/step-auxiliary-clock.sh restore '${new Date().toISOString()}'`);
      console.log('PASS original wall clock restored and time synchronization resumed');
    }
  }
} else throw new Error('Use module-denied, metrics-alerts, multisource-drift or scheduled-logs');
console.log(`PASS ${action}`);
