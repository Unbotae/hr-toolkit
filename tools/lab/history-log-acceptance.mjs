import fs from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';

// Parent prepares HistoryLogFixture as appuser first. No SSH, configuration writes, uploads, or fixture deletion here.
// node tools/lab/history-log-acceptance.mjs all --fixture-root /home/appuser/.../hr_history_h20261015a
// Actions: all, history, find, search, stop. Evidence and fixtures are retained for review.
const BASE = 'http://127.0.0.1:18195/hr-toolkit/';
const RESULTS = 'E:/hr-toolkit-lab/results-20261015';
const KEY = 'E:/hr-toolkit-lab/acceptance-ssh-20261015';
const DAY = '2099-10-15';
const [action, option, fixtureRoot, ...extra] = process.argv.slice(2);
const executionId = new Date().toISOString().replace(/[^0-9]/g, '') + '_' + crypto.randomBytes(4).toString('hex');
const directory = path.join(RESULTS, `history-log-${action}-${executionId}`);
const windowId = `history-log-${executionId}`;
const report = { action, base: BASE, fixtureRoot, startedAt: new Date().toISOString(), cases: [],
  scope: 'Native API observations only; no browser/UI claim. No binding, paths, schedules, or source ownership are changed.' };
const secrets = new Set();
const jobs = new Set();
let headers = {}, ready = false, loggedIn = false, unlocked = false, original, model, files;

function ensure(value, message, details) {
  if (!value) { const error = new Error(message); error.details = details; throw error; }
}
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
const sha256 = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
function redact(value) {
  if (typeof value === 'string') {
    for (const secret of secrets) value = value.split(secret).join('[REDACTED]');
    return value;
  }
  if (Array.isArray(value)) return value.map(redact);
  if (value && typeof value === 'object') return Object.fromEntries(Object.entries(value).map(([key, item]) =>
    [key, /password|cookie|token|secret|salt/i.test(key) ? '[REDACTED]' : redact(item)]));
  return value;
}
async function save() {
  if (!ready) return;
  await fs.writeFile(path.join(directory, 'cases.json.tmp'), JSON.stringify(redact(report), null, 2));
  await fs.rename(path.join(directory, 'cases.json.tmp'), path.join(directory, 'cases.json'));
}
async function check(name, operation, fatal = true) {
  const item = { name, status: 'RUNNING', startedAt: new Date().toISOString() };
  report.cases.push(item); console.log(`RUN ${name}`);
  try { item.evidence = await operation(); item.status = 'PASS'; }
  catch (error) { item.status = 'FAIL'; item.error = String(error.message); item.details = error.details; if (fatal) throw error; }
  finally { item.finishedAt = new Date().toISOString(); console.log(`${item.status} ${name}`); await save(); }
}
async function raw(route, method = 'GET', body) {
  ensure(route.startsWith('api/') && !route.includes('..'), 'Unexpected API route');
  const response = await fetch(new URL(route, BASE), { method, redirect: 'error', headers: { ...headers,
    ...(body === undefined ? {} : { 'Content-Type': 'application/json' }) },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(30000) });
  const bytes = Buffer.from(await response.arrayBuffer());
  ensure(response.ok, `${route.split('?')[0]}: HTTP ${response.status}`,
    { status: response.status, body: bytes.toString('utf8').slice(0, 2000) });
  return { response, bytes };
}
async function json(route, method, body) { return JSON.parse((await raw(route, method, body)).bytes.toString('utf8')); }
const query = (route, values) => `${route}?${new URLSearchParams(Object.entries(values).map(([key, value]) => [key, String(value)]))}`;
function binding(view) {
  const app = view.applicationConfig;
  return { state: view.state, bindingVerified: view.bindingVerified, project: view.project, paths: view.paths,
    application: { path: app?.path, fingerprint: app?.fingerprint, selectedDatabaseId: app?.selectedDatabaseId,
      logDirectory: app?.logDirectory }, modules: view.modules };
}
async function guard() {
  const current = binding(await json('api/init/draft'));
  ensure(same(current, original), 'Binding or paths changed concurrently; no settings overwrite/automatic restore was attempted');
  return current;
}
const content = file => file.lines.join('\n') + '\n';
const offsetOf = (file, index) => Buffer.byteLength(file.lines.slice(0, index).map(line => line + '\n').join(''), 'utf8');
function buildModel(id) {
  const main = `hmain_${id}`, exact = `hexact_${id}`, other = `hother_${id}`, stop = `hstop_${id}`;
  const entry = (type, date, segment, lines) => ({ type, date, segment, lines,
    name: date ? `longshine.${type}.${date}.${segment}.log` : `longshine.${type}.log` });
  return { main, exact, stop, items: [
    entry(main, null, null, [`${DAY} 23:59:59 INFO EmployeeId current-only`]),
    entry(main, '2099-10-14', 0, [`${DAY} 00:00:00 ERROR EmployeeId previous-date`]),
    entry(main, '2099-10-16', 0, [`${DAY} 00:00:00 ERROR EmployeeId next-date`]),
    entry(main, DAY, 2, [`${DAY} 10:00:00 INFO begin-2 开头中文`, `${DAY} 10:00:01 ERROR EmployeeId missing 人事中文`,
      `${DAY} 10:00:02 INFO after-2`, `${DAY} 10:05:00 ERROR employeeId duplicate 中文`,
      `${DAY} 10:05:01 INFO after-duplicate`, `${DAY} 10:10:00 INFO final-2`]),
    entry(main, DAY, 10, [`${DAY} 11:00:00 INFO begin-10`, `${DAY} 11:00:01 ERROR EmployeeId missing 人事中文`, `${DAY} 11:00:02 INFO after-10`]),
    entry(exact, DAY, 2, ['needle', 'Needle', 'prefix needle suffix', '  needle  ']),
    entry(other, DAY, 2, [`${DAY} 10:00:01 ERROR EmployeeId other-type`]),
  ], stopName: `longshine.${stop}.${DAY}.2.log` };
}
const fixture = (type, segment) => model.items.find(file => file.type === type && file.date === DAY && file.segment === segment);
const listed = file => files.find(item => item.path === `${fixtureRoot}/${file.name}`);
async function prepareContext() {
  const password = crypto.createHash('sha256').update(await fs.readFile(KEY)).digest('base64url'); secrets.add(password);
  const login = await raw('api/auth/login', 'POST', { username: 'admin', password: 'admin' });
  const auth = JSON.parse(login.bytes.toString('utf8'));
  const cookie = login.response.headers.get('set-cookie')?.split(';')[0];
  ensure(cookie && auth.csrfToken, 'Missing login cookie or CSRF');
  secrets.add(cookie); secrets.add(cookie.slice(cookie.indexOf('=') + 1)); secrets.add(auth.csrfToken);
  headers = { Cookie: cookie, 'X-CSRF-Token': auth.csrfToken, 'X-Browser-Window-Id': windowId }; loggedIn = true;
  const grant = await json('api/security/unlock', 'POST', { windowId, password });
  ensure(grant.unlockToken, 'Existing derived secondary password was not accepted');
  headers['X-Unlock-Token'] = grant.unlockToken; secrets.add(grant.unlockToken); unlocked = true;
  const initial = await json('api/init/draft'); original = binding(initial);
  ensure(initial.state === 'READY' && initial.bindingVerified, 'AUX must already be initialized and bound');
  const root = initial.applicationConfig?.logDirectory;
  ensure(typeof root === 'string' && root.startsWith('/home/appuser/') && path.posix.normalize(root) === root,
    'Current application log root is not an absolute appuser path');
  ensure(path.posix.dirname(fixtureRoot) === root, 'Fixture must be exactly one directory below the existing log root');
  const id = path.posix.basename(fixtureRoot).replace(/^hr_history_/, '');
  ensure(/^[a-z][a-z0-9_]{5,32}$/.test(id) && path.posix.basename(fixtureRoot) === `hr_history_${id}`, 'Invalid fixture run ID');
  const preview = await json(query('api/files/preview', { path: `${fixtureRoot}/fixture.json`, encoding: 'UTF-8' }));
  ensure(preview.sizeBytes <= 4096, 'Fixture manifest is oversized');
  const manifest = JSON.parse(preview.content);
  ensure(manifest.version === 1 && manifest.runId === id && manifest.date === DAY && manifest.owner === 'appuser'
    && Buffer.from(manifest.rootBase64, 'base64').toString('utf8') === fixtureRoot
    && Number.isInteger(manifest.stopMiB) && manifest.stopMiB >= 8 && manifest.stopMiB <= 256, 'Fixture manifest differs');
  model = buildModel(id);
  files = (await json('api/logs/history/files')).files;
  ensure(Array.isArray(files), 'Expected history files array');
  for (const file of model.items) {
    const item = listed(file);
    ensure(item && item.type === file.type && item.logDate === file.date && item.segment === file.segment,
      `Fixture not discoverable with expected metadata: ${file.name}`);
    ensure(item.sizeBytes === Buffer.byteLength(content(file), 'utf8'), `Fixture byte count differs: ${file.name}`);
  }
  const stop = files.find(item => item.path === `${fixtureRoot}/${model.stopName}`);
  ensure(stop?.type === model.stop && stop.sizeBytes === manifest.stopMiB * 1024 * 1024, 'Stop fixture missing or wrong size');
  ensure(files.filter(item => [model.main, model.exact, model.stop, `hother_${id}`].includes(item.type))
    .every(item => path.posix.dirname(item.path) === fixtureRoot), 'Fixture type collides with files outside its private directory');
  report.original = original; report.manifest = manifest;
  return { manifest, fixtureFiles: model.items.length + 1, configurationWrites: 0 };
}
async function testHistoryOrdering() {
  await guard();
  const own = files.filter(file => file.type === model.main);
  const expected = [model.items[0], model.items[2], fixture(model.main, 10), fixture(model.main, 2), model.items[1]].map(file => file.name);
  ensure(same(own.map(file => file.fileName), expected), 'History list is not current-first/date-descending/numeric-segment-descending', { expected, actual: own });
  ensure(own[0].current && own.slice(1).every(file => !file.current), 'Current/archive flags differ');
  const sources = (await json('api/logs/sources')).sources;
  ensure(sources.some(source => source.path === listed(model.items[0]).path), 'Current fixture missing from live sources');
  ensure(!sources.some(source => model.items.filter(file => file.date).some(file => source.path === listed(file).path)),
    'Historical fixture leaked into live sources');
  return { expected, actual: own, liveFixtureCount: sources.filter(source => path.posix.dirname(source.path) === fixtureRoot).length };
}
async function testHistoryBytes() {
  await guard();
  const file = fixture(model.main, 2), id = listed(file).id, bytes = Buffer.from(content(file), 'utf8');
  const chunk = await json(query('api/logs/history/chunk', { fileId: id, offset: 0 }));
  ensure(chunk.content === content(file) && chunk.startOffset === 0 && chunk.startLineNumber === 1
    && chunk.nextOffset === bytes.length && chunk.fileSize === bytes.length && !chunk.hasPrevious && !chunk.hasNext, 'History chunk content/byte offsets differ');
  const download = (await raw(query('api/logs/history/download', { fileId: id }))).bytes;
  ensure(download.equals(bytes), 'Historical download differs from the complete UTF-8 fixture');
  await fs.writeFile(path.join(directory, file.name), download, { flag: 'wx' });
  return { chunk, downloadBytes: download.length, sha256: sha256(download) };
}
async function testTimeJump() {
  await guard();
  const file = fixture(model.main, 2), fileId = listed(file).id, evidence = [];
  for (const [time, index] of [['09:59:59', 0], ['10:00:02', 2], ['10:02:00', 3]]) {
    const found = await json(query('api/logs/history/time', { fileId, target: `${DAY} ${time}` }));
    ensure(found.offset === offsetOf(file, index), 'Time jump differs from independently calculated UTF-8 byte offset');
    const chunk = await json(query('api/logs/history/chunk', { fileId, offset: found.offset }));
    ensure(chunk.startOffset === found.offset && chunk.startLineNumber === index + 1
      && chunk.content === file.lines.slice(index).join('\n') + '\n', 'Time jump returned wrong line number/content');
    evidence.push({ target: time, offset: found.offset, startLineNumber: chunk.startLineNumber });
  }
  return evidence;
}
async function testDirectionalFind() {
  await guard();
  const file = fixture(model.main, 2), fileId = listed(file).id;
  const find = values => json(query('api/logs/history/find', { fileId, query: 'ERROR', fromOffset: 0, direction: 'next', caseSensitive: true, ...values }));
  const first = await find({}), second = await find({ fromOffset: first.nextOffset });
  const previous = await find({ fromOffset: second.offset, direction: 'previous' });
  for (const [match, index] of [[first, 1], [second, 3], [previous, 1]]) ensure(match.found && match.offset === offsetOf(file, index)
    && match.nextOffset === offsetOf(file, index + 1) && match.lineNumber === index + 1 && match.line === file.lines[index], 'Directional find returned wrong native offset/line');
  const insensitive = await find({ query: 'employeeid', caseSensitive: false });
  ensure(insensitive.offset === first.offset && insensitive.found, 'Case-insensitive history find missed mixed-case text');
  const absent = await find({ query: 'employeeid', caseSensitive: true });
  ensure(!absent.found && absent.offset === -1 && absent.nextOffset === -1 && absent.lineNumber === -1, 'Case-sensitive negative find differs');
  const chinese = await find({ query: '人事中文' }); ensure(chinese.found && chinese.offset === first.offset, 'Chinese find offset differs');
  return { first, second, previous, insensitive, absent, chinese };
}
async function startSearch(type, keyword, caseSensitive = false, exact = false) {
  await guard();
  const view = await json('api/logs/search', 'POST', { type, dateFrom: DAY, dateTo: DAY, keyword, caseSensitive, exact });
  ensure(typeof view.id === 'string' && /^[a-f0-9-]{36}$/.test(view.id), 'Search did not return a job ID');
  jobs.add(view.id); return view;
}
async function waitSearch(id, expected) {
  const deadline = Date.now() + 20000;
  while (Date.now() < deadline) {
    const view = await json(`api/logs/search/${encodeURIComponent(id)}`);
    ensure(view.id === id, 'Search returned a different job');
    if (!['RUNNING', 'STOPPING'].includes(view.state)) {
      ensure(view.state === expected && !view.error && Number.isFinite(view.finishedAt), `Search terminal state ${view.state}; expected ${expected}`);
      jobs.delete(id); return view;
    }
    await sleep(100);
  }
  throw new Error('Search did not reach a terminal state in 20 seconds; this job will be stopped in finally');
}
function expectedHit(file, index) {
  return { fileId: listed(file).id, fileName: file.name, logDate: file.date, segment: file.segment, lineNumber: index + 1,
    offset: offsetOf(file, index), timestamp: file.lines[index].match(/^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})/)?.[1] ?? null,
    line: file.lines[index], before: file.lines[index - 1] ?? null, after: file.lines[index + 1] ?? null };
}
async function searchAndAssert(type, keyword, sensitive, exact, expected, totalFiles) {
  const started = await startSearch(type, keyword, sensitive, exact), done = await waitSearch(started.id, 'COMPLETED');
  ensure(!done.truncated && done.totalFiles === totalFiles && done.scannedFiles === totalFiles, 'Search candidate count/truncation differs');
  const actual = done.matches.map(hit => Object.fromEntries(Object.keys(expected[0] ?? expectedHit(fixture(model.main, 2), 1)).map(key => [key, hit[key]])));
  ensure(same(actual, expected), 'Search hit order, scope, case, UTF-8 offsets, line numbers, or before/after context differs', { actual, expected, job: done });
  return done;
}
async function testSearchScopeOrderAndContext() {
  const two = fixture(model.main, 2), ten = fixture(model.main, 10);
  return searchAndAssert(model.main, 'employeeid', false, false,
    [expectedHit(two, 1), expectedHit(two, 3), expectedHit(ten, 1)], 2);
}
async function testSearchCaseAndChinese() {
  const expected = [expectedHit(fixture(model.main, 2), 1), expectedHit(fixture(model.main, 10), 1)];
  return { sensitive: await searchAndAssert(model.main, 'EmployeeId', true, false, expected, 2),
    chinese: await searchAndAssert(model.main, '人事中文', true, false, expected, 2) };
}
async function testExactSearch() {
  const file = fixture(model.exact, 2);
  return { exactSensitive: await searchAndAssert(model.exact, 'needle', true, true, [0, 3].map(index => expectedHit(file, index)), 1),
    exactInsensitive: await searchAndAssert(model.exact, 'needle', false, true, [0, 1, 3].map(index => expectedHit(file, index)), 1),
    containsSensitive: await searchAndAssert(model.exact, 'needle', true, false, [0, 2, 3].map(index => expectedHit(file, index)), 1) };
}
async function testSearchStop() {
  const started = await startSearch(model.stop, `STOP_NEVER_MATCH_${report.manifest.runId}`, true, false);
  const observed = await json(`api/logs/search/${encodeURIComponent(started.id)}`);
  ensure(observed.state === 'RUNNING', 'Stop race: fixture finished before cancellation; prepare a fresh larger stop-MiB fixture, not a false PASS', observed);
  const stopping = await json(`api/logs/search/${encodeURIComponent(started.id)}/stop`, 'POST', {});
  ensure(['STOPPING', 'STOPPED'].includes(stopping.state), 'Stop was not accepted while the job was active');
  const stopped = await waitSearch(started.id, 'STOPPED');
  ensure(stopped.totalFiles === 1 && !stopped.truncated && stopped.matches.length === 0, 'Stopped search did not preserve its isolated scope');
  await sleep(300);
  const stable = await json(`api/logs/search/${encodeURIComponent(started.id)}`);
  ensure(same(stopped, stable), 'Stopped search continued changing after reaching STOPPED');
  return { observed, stopping, stopped, stable };
}
async function main() {
  ensure(['all', 'history', 'find', 'search', 'stop'].includes(action) && option === '--fixture-root' && !extra.length,
    'Usage: history-log-acceptance.mjs all|history|find|search|stop --fixture-root /home/appuser/.../hr_history_<run-id>');
  ensure(typeof fixtureRoot === 'string' && fixtureRoot.startsWith('/home/appuser/') && path.posix.normalize(fixtureRoot) === fixtureRoot, 'Invalid fixture path');
  await fs.mkdir(directory, { recursive: true }); ready = true;
  await check('existing-auth-and-isolated-appuser-fixture', prepareContext);
  if (['all', 'history'].includes(action)) {
    await check('history-current-date-numeric-order', testHistoryOrdering);
    await check('history-utf8-chunk-and-complete-download', testHistoryBytes);
  }
  if (['all', 'find'].includes(action)) {
    await check('history-time-jump-byte-offsets', testTimeJump);
    await check('history-next-previous-case-and-chinese-find', testDirectionalFind);
  }
  if (['all', 'search'].includes(action)) {
    await check('search-date-type-numeric-order-and-context', testSearchScopeOrderAndContext);
    await check('search-case-and-chinese', testSearchCaseAndChinese);
    await check('search-exact-versus-substring', testExactSearch);
  }
  if (['all', 'stop'].includes(action)) await check('search-stop-actual-running-job', testSearchStop);
}
try { await main(); }
catch (error) {
  report.error = String(error.message);
  if (!report.cases.some(item => item.status === 'FAIL')) console.log('FAIL action');
} finally {
  for (const id of jobs) await check('finally-stop-own-search-' + id, async () => {
    const view = await json(`api/logs/search/${encodeURIComponent(id)}`);
    if (['RUNNING', 'STOPPING'].includes(view.state)) {
      await json(`api/logs/search/${encodeURIComponent(id)}/stop`, 'POST', {});
      return waitSearch(id, 'STOPPED');
    }
    return view;
  }, false);
  // No path was changed by this harness. Never overwrite another actor's settings to fake restoration.
  if (original) await check('finally-original-paths-and-binding-unchanged', guard, false);
  if (unlocked) await check('finally-lock-own-window', async () => {
    await raw('api/security/lock', 'POST', { windowId }); return { locked: true };
  }, false);
  if (loggedIn) await check('finally-logout-own-session', async () => { await raw('api/auth/logout', 'POST', {}); return { loggedOut: true }; }, false);
  report.finishedAt = new Date().toISOString();
  report.status = report.error || report.cases.some(item => item.status === 'FAIL') ? 'FAILED' : 'PASSED';
  await save(); console.log(`${report.status === 'PASSED' ? 'PASS' : 'FAIL'} ${action ?? 'action'}`);
  if (report.status === 'FAILED') process.exitCode = 1;
}
