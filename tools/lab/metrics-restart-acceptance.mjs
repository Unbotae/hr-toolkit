import fs from 'node:fs/promises';
import crypto from 'node:crypto';
import { execFileSync } from 'node:child_process';

const base = 'http://127.0.0.1:18195/hr-toolkit/';
const key = 'E:/hr-toolkit-lab/acceptance-ssh-20261015';
const out = `E:/hr-toolkit-lab/results-20261015/metrics-restart-${Date.now()}.json`;
const stopMilliseconds = Number(process.argv[2] || 190000);
if (!Number.isInteger(stopMilliseconds) || stopMilliseconds < 20000 || stopMilliseconds > 300000)
  throw new Error('Stop interval must be 20000..300000 ms');
const secret = crypto.createHash('sha256').update(await fs.readFile(key)).digest('base64url');
const cases = [];
const ensure = (value, message) => { if (!value) throw new Error(message); };
const wait = delay => new Promise(resolve => setTimeout(resolve, delay));
const ssh = command => execFileSync('ssh', ['-i', key, '-p', '2241', '-o', 'BatchMode=yes',
  'root@127.0.0.1', command], { encoding: 'utf8', timeout: 90000 }).trim();
let headers = {};
async function api(route, method = 'GET', body) {
  const response = await fetch(base + route, { method,
    headers: { ...headers, 'Content-Type': 'application/json' },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(180000) });
  ensure(response.ok, `${route}: HTTP ${response.status}`);
  return response;
}
async function json(...args) { return (await api(...args)).json(); }
async function login() {
  let ready = false;
  for (let n = 0; n < 180; n++) {
    try { if ((await fetch(base + 'api/bootstrap', { signal: AbortSignal.timeout(2000) })).ok) { ready = true; break; } }
    catch { /* Cold isolated VM start. */ }
    await wait(1000);
  }
  ensure(ready, 'Auxiliary console did not restart');
  const response = await api('api/auth/login', 'POST', { username: 'admin', password: 'admin' });
  const auth = await response.json();
  headers = { Cookie: response.headers.get('set-cookie').split(';')[0], 'X-CSRF-Token': auth.csrfToken,
    'X-Browser-Window-Id': 'metrics-restart' };
  const unlocked = await json('api/security/unlock', 'POST', { windowId: 'metrics-restart', password: secret });
  headers['X-Unlock-Token'] = unlocked.unlockToken;
}
async function check(name, task) {
  const item = { name, status: 'RUNNING' }; cases.push(item);
  try { item.evidence = await task(); item.status = 'PASS'; console.log('PASS ' + name); return item.evidence; }
  catch (error) { item.status = 'FAIL'; item.error = error.message; throw error; }
  finally { await fs.writeFile(out, JSON.stringify(cases, null, 2)); }
}

await login();
const before = await json('api/metrics/refresh', 'POST', {});
ensure(before.current.memoryPercent != null, 'No real memory sample before restart');
const marker = before.current.timestamp;
const stoppedAt = Date.now();
const historyFile = '/home/appuser/hr-toolkit-aux/work/metrics/metrics-'
  + new Date(marker).toISOString().slice(0, 10) + '.jsonl';
let stoppedHistory = '';
try {
  await check('console-stop-does-not-stop-database-or-delete-history', async () => {
    const mysqlBefore = ssh('pgrep -x mysqld');
    ssh('sh /home/appuser/stop-auxiliary-console.sh');
    stoppedHistory = ssh(`cat '${historyFile}'`);
    await wait(stopMilliseconds);
    const mysqlAfter = ssh('pgrep -x mysqld');
    ensure(mysqlBefore === mysqlAfter, 'Stopping console restarted or stopped native MySQL');
    return { mysqlPid: mysqlAfter, beforeSample: marker, stoppedAt };
  });
} finally {
  ssh('sh /home/appuser/start-auxiliary-console.sh');
}
await login();
await check('real-history-returns-after-console-restart-with-fixed-axis', async () => {
  const after = await json('api/metrics?range=1h');
  ensure(!after.historyError, 'Resource history failed to load after restart');
  ensure(after.endAt - after.startAt === 3600000, 'Restart compressed the one-hour axis');
  const bucket = after.startAt + Math.floor((marker - after.startAt) / 60000) * 60000;
  ensure(after.memorySeries.some(point => point.timestamp === bucket), 'Pre-restart memory sample missing from persisted history');
  ensure(after.memorySeries.some(point => point.timestamp >= stoppedAt), 'No post-restart memory observations');
  const restoredHistory = ssh(`cat '${historyFile}'`);
  ensure(restoredHistory.startsWith(stoppedHistory), 'Console restart rewrote existing history bytes');
  const previous = stoppedHistory.split('\n').filter(Boolean).map(line => JSON.parse(line));
  const next = restoredHistory.slice(stoppedHistory.length).split('\n').filter(Boolean).map(line => JSON.parse(line));
  ensure(next.length > 0, 'No appended raw samples after console restart');
  const rawGap = next[0].timestamp - previous.at(-1).timestamp;
  if (stopMilliseconds >= 190000) {
    ensure(rawGap > after.gapThresholdMillis, 'Raw collection did not preserve the real stopped interval');
    ensure(after.memorySeries.some((point, index, points) => index > 0
      && point.timestamp - points[index - 1].timestamp > after.gapThresholdMillis),
    'API history concealed the stopped interval instead of leaving a chart gap');
  }
  return { marker, restartedCurrent: after.current.timestamp, beforeSampleBucket: bucket,
    rangeStart: after.startAt, rangeEnd: after.endAt, memoryPoints: after.memorySeries.length,
    gapThresholdMillis: after.gapThresholdMillis, rawGap, unchangedPrefixBytes: Buffer.byteLength(stoppedHistory),
    unchangedPrefixSha256: crypto.createHash('sha256').update(stoppedHistory).digest('hex') };
});
console.log('PASS metrics restart native acceptance');
