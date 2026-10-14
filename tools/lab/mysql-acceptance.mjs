import fs from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';
import { inflateRawSync } from 'node:zlib';
import { execFileSync } from 'node:child_process';

// Not run during development. Requires the already-initialized auxiliary console.
// node tools/lab/mysql-acceptance.mjs bind
// node tools/lab/mysql-acceptance.mjs terminal-suite
// node tools/lab/mysql-acceptance.mjs upgrade-suite [--schema-db E:/.../UpdTabSql.db]
// Runtime writes: this console, this MySQL schema's run-owned HR_TOOLKIT_ objects,
// and a unique evidence directory below RESULTS. No SSH, installation or Git.
const BASE = 'http://127.0.0.1:18195/hr-toolkit/';
const DATABASE = 'hr_toolkit_acceptance';
const APPLICATION = '/home/appuser/aux-mysql-application-private.yml';
const RESULTS = 'E:/hr-toolkit-lab/results-20261015';
const KEY = 'E:/hr-toolkit-lab/acceptance-ssh-20261015';
const DEFAULT_SCHEMA = path.join(RESULTS, 'upgrade-fixture-v2/UpdTabSql.db');
const MODULES = ['WORKSPACE', 'DATABASE', 'REDIS', 'LOGS', 'MIDDLEWARE', 'FRONTEND',
  'WAR', 'INTERFACE', 'INJECTION', 'FILES', 'TERMINAL', 'BACKUP'];
const [action, ...arguments_] = process.argv.slice(2);
const runId = new Date().toISOString().replace(/[^0-9]/g, '') + '_' + crypto.randomBytes(3).toString('hex');
const directory = path.join(RESULTS, `mysql-${action}-${runId}`);
const secrets = new Set();
const clients = [];
const report = { action, runId, base: BASE, database: DATABASE, application: APPLICATION,
  startedAt: new Date().toISOString(), status: 'RUNNING', cases: [], events: [], objects: [],
  scope: 'Isolated fixtures only; not company-standard full business upgrade acceptance.' };
let bindingSignature;
let secondaryPassword;
let evidenceReady = false;
let authentication;

function ensure(condition, message) {
  if (!condition) throw new Error(message);
}

function clean(value) {
  if (typeof value === 'string') {
    let text = value;
    for (const secret of secrets) if (secret) text = text.split(secret).join('[REDACTED]');
    return text.replace(/\b(password|passwd|pwd|unlockToken|csrfToken)\s*[=:]\s*[^\s,;]+/gi, '$1=[REDACTED]')
      .replace(/(\/\/)[^\s/:]+:[^\s/@]+@/g, '$1[REDACTED]@');
  }
  if (Array.isArray(value)) return value.map(clean);
  if (value && typeof value === 'object') {
    return Object.fromEntries(Object.entries(value).map(([key, item]) => [key,
      /password|cookie|token|salt|securityanswer|secret/i.test(key) ? '[REDACTED]' : clean(item)]));
  }
  return value;
}

async function saveReport() {
  if (!evidenceReady) return;
  const file = path.join(directory, 'cases.json');
  await fs.writeFile(file + '.tmp', JSON.stringify(clean(report), null, 2));
  await fs.rename(file + '.tmp', file);
}

async function saveText(name, text) {
  await fs.writeFile(path.join(directory, name), clean(text), { flag: 'wx' });
}

async function check(name, operation, fatal = true) {
  console.log(`RUN ${name}`);
  const item = { name, status: 'RUNNING', startedAt: new Date().toISOString() };
  report.cases.push(item);
  await saveReport();
  try {
    item.evidence = await operation();
    item.status = 'PASS';
  } catch (error) {
    item.status = 'FAIL';
    item.error = clean(String(error?.message ?? error));
    if (fatal) throw error;
  } finally {
    item.finishedAt = new Date().toISOString();
    console.log(`${item.status} ${name}`);
    await saveReport();
  }
  return item.evidence;
}

const sleep = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));

async function within(promise, milliseconds, label) {
  let timer;
  try {
    return await Promise.race([promise, new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error(label)), milliseconds);
    })]);
  } finally { clearTimeout(timer); }
}

async function http(route, { method = 'GET', body, headers = {}, timeout = 30000, binary = false } = {}) {
  ensure(route.startsWith('api/') && !route.includes('..'), 'Unexpected API route');
  const response = await fetch(new URL(route, BASE), { method, redirect: 'error',
    headers: { ...headers, ...(binary ? { 'Content-Type': 'application/octet-stream' }
      : body === undefined ? {} : { 'Content-Type': 'application/json' }) },
    ...(body === undefined ? {} : { body: binary ? body : JSON.stringify(body) }),
    signal: AbortSignal.timeout(timeout) });
  const bytes = Buffer.from(await response.arrayBuffer());
  let data;
  if ((response.headers.get('content-type') ?? '').includes('json')) {
    try { data = JSON.parse(bytes.toString('utf8')); } catch { /* Retain HTTP evidence for malformed JSON. */ }
  }
  return { status: response.status, ok: response.ok, headers: response.headers, bytes, data };
}

function successful(response, label) {
  ensure(response.ok, `${label}: HTTP ${response.status}; ${clean(response.bytes.toString('utf8').slice(0, 4000))}`);
  return response;
}

async function login() {
  const response = successful(await http('api/auth/login', { method: 'POST',
    body: { username: 'admin', password: 'admin' } }), 'login');
  const cookie = response.headers.get('set-cookie')?.split(';')[0];
  ensure(cookie && response.data?.csrfToken, 'Missing login cookie or CSRF token');
  secrets.add(cookie); secrets.add(response.data.csrfToken);
  return { cookie, csrf: response.data.csrfToken };
}

async function client(session, label) {
  const windowId = `mysql-${runId}-${label}`;
  const headers = { Cookie: session.cookie, 'X-CSRF-Token': session.csrf, 'X-Browser-Window-Id': windowId };
  const grant = successful(await http('api/security/unlock', { method: 'POST', headers,
    body: { windowId, password: secondaryPassword } }), 'secondary-unlock');
  ensure(grant.data?.unlockToken, 'Missing secondary unlock token');
  secrets.add(grant.data.unlockToken);
  headers['X-Unlock-Token'] = grant.data.unlockToken;
  const value = {
    label, windowId, headers, connected: false,
    raw: (route, options = {}) => http(route, { ...options, headers }),
    async json(route, method = 'GET', body, timeout = 30000) {
      const response = successful(await this.raw(route, { method, body, timeout }), route);
      ensure(response.data !== undefined, `${route}: expected JSON response`);
      return response.data;
    },
  };
  clients.push(value);
  return value;
}

function validateTarget(view) {
  const app = view.applicationConfig;
  ensure(view.state === 'READY', 'Auxiliary console must already be READY; this script never creates a password');
  ensure(view.project?.databaseType?.toUpperCase() === 'MYSQL' && app?.databaseType?.toLowerCase().includes('mysql'),
    'Expected a MYSQL application binding');
  ensure(app.path === APPLICATION && app.databaseName === DATABASE, 'Binding is not the dedicated acceptance application/database');
  ensure(['127.0.0.1', 'localhost', '::1'].includes(app.databaseHost), 'MySQL must be local to the auxiliary VM');
  ensure(view.bindingVerified && app.fingerprint, 'Application binding is incomplete');
  return JSON.stringify([app.path, app.fingerprint, app.selectedDatabaseId, app.databaseHost,
    app.databasePort, app.databaseName, app.databaseUsername]);
}

async function guard(c) {
  const view = await c.json('api/init/draft');
  const signature = validateTarget(view);
  if (bindingSignature === undefined) bindingSignature = signature;
  ensure(signature === bindingSignature, 'Application binding changed during acceptance; refusing further SQL');
  return view;
}

async function connect(c) {
  await guard(c);
  const view = await c.json('api/database/terminal/connect', 'POST', { temporary: false });
  c.connected = true;
  ensure(view.connection?.connected && view.connection.mode === DATABASE, 'Terminal connection is not in the acceptance database');
  const result = await sql(c, 'SELECT DATABASE(), CURRENT_USER(), VERSION()');
  ensure(result.rows[0]?.[0] === DATABASE, 'Actual JDBC database differs from the requested target');
  return { connection: view.connection, identity: result.rows };
}

async function execute(c, text, pageSize = 50) {
  await guard(c);
  return c.json('api/database/terminal/execute', 'POST', { sql: text, pageSize }, 90000);
}

async function sql(c, text, pageSize = 50) {
  const view = await execute(c, text, pageSize);
  ensure(view.result?.status === 'SUCCEEDED', `SQL failed: ${JSON.stringify(clean(view.result))}`);
  return view.result;
}

function object(kind) {
  const name = `HR_TOOLKIT_MYSQL_${runId}_${kind}`;
  ensure(/^HR_TOOLKIT_[A-Za-z0-9_]+$/.test(name) && name.length <= 64, 'Unsafe acceptance object name');
  return name;
}

function qualified(name) {
  ensure(/^HR_TOOLKIT_[A-Za-z0-9_]+$/.test(name) && name.length <= 64, 'SQL object is outside the test prefix');
  return `\`${DATABASE}\`.\`${name}\``;
}

async function absent(c, names) {
  for (const name of names) {
    qualified(name);
    const result = await sql(c, `SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='${DATABASE}' AND TABLE_NAME='${name}'`);
    ensure(Number(result.rows[0]?.[0]) === 0, 'Run-owned fixture unexpectedly exists before execution');
  }
  return { absent: names };
}

async function cleanup(c, definitions) {
  if (report.cases.some(item => item.status === 'FAIL')) {
    report.events.push({ name: 'objects-retained-for-debugging', objects: definitions });
    return;
  }
  await check('cleanup-run-owned-objects', async () => {
    for (const [kind, name] of definitions) await sql(c, `DROP ${kind} IF EXISTS ${qualified(name)}`);
    return { removed: definitions };
  }, false);
}

async function bind(c) {
  await check('settings-bind-mysql-other', async () => {
    const before = await c.json('api/init/draft');
    ensure(before.state === 'READY', 'First-run initialization is not authorized by this script');
    const backup = await c.json('api/database/backup');
    const upgrade = await c.json('api/database/upgrade');
    ensure(!backup.running && upgrade.job?.status !== 'RUNNING', 'Auxiliary console has an active operation');
    const response = await c.json('api/settings/initialization/bind', 'POST', {
      applicationName: 'MySQL acceptance', middlewareType: 'OTHER', databaseType: 'MYSQL',
      interfaceEnabled: false, path: APPLICATION,
    });
    validateTarget(response.view);
    ensure(response.view.project.middlewareType === 'OTHER', 'Middleware type was not saved');
    return response;
  });
  const required = new Set(['WORKSPACE', 'DATABASE', 'MIDDLEWARE']);
  for (const key of MODULES) {
    await check(`module-${key.toLowerCase()}`, async () => {
      // Unsupported/undeclared components are explicitly skipped, not marked PASSED.
      if (['FRONTEND', 'WAR', 'INTERFACE', 'INJECTION', 'BACKUP'].includes(key)) {
        const view = await c.json(`api/settings/initialization/modules/${key}/skip`, 'POST', {});
        ensure(view.modules.find(item => item.key === key)?.status === 'SKIPPED', 'Module skip was not persisted');
        return { status: 'SKIPPED', reason: 'Not needed by this MYSQL/OTHER database acceptance' };
      }
      const view = await c.json(`api/settings/initialization/modules/${key}/verify`, 'POST', {});
      const module = view.modules.find(item => item.key === key);
      ensure(module && ['PASSED', 'FAILED'].includes(module.status), 'Module did not produce a verification result');
      ensure(!required.has(key) || module.status === 'PASSED', `Required module ${key} did not verify: ${module?.message}`);
      return module;
    });
  }
  await check('pending-capabilities-and-confirm-without-password-reset', async () => {
    const pending = await c.json('api/capabilities');
    ensure(pending['settings.write']?.available && !pending['db.terminal']?.available && !pending['db.update']?.available,
      'New MYSQL binding became usable before confirmation');
    const view = await c.json('api/settings/initialization/complete', 'POST', { acceptUnavailable: true });
    validateTarget(view);
    const capabilities = await c.json('api/capabilities');
    ensure(capabilities['db.terminal']?.available && capabilities['db.update']?.available, 'Database capabilities are still unavailable');
    ensure(!capabilities['tomcat.control']?.available && !capabilities['db.backup.mode']?.available,
      'MYSQL/OTHER unexpectedly enabled Tomcat or DM backup');
    // No completion request above contains password, question or answer fields.
    const probe = await client(await login(), 'password-preserved');
    return { view, capabilities, existingSecondaryPasswordStillAccepted: Boolean(probe.headers['X-Unlock-Token']) };
  });
}

// Read the central directory rather than searching compressed bytes for XML text.
function zipEntry(bytes, wanted) {
  let eocd = -1;
  for (let at = bytes.length - 22; at >= Math.max(0, bytes.length - 65557); at--) {
    if (bytes.readUInt32LE(at) === 0x06054b50 && at + 22 + bytes.readUInt16LE(at + 20) === bytes.length) {
      eocd = at; break;
    }
  }
  ensure(eocd >= 0 && bytes.readUInt16LE(eocd + 4) === 0 && bytes.readUInt16LE(eocd + 6) === 0, 'Unsupported XLSX archive');
  const entries = bytes.readUInt16LE(eocd + 10);
  let at = bytes.readUInt32LE(eocd + 16);
  for (let index = 0; index < entries; index++) {
    ensure(at + 46 <= eocd && bytes.readUInt32LE(at) === 0x02014b50, 'Invalid ZIP central directory');
    const flags = bytes.readUInt16LE(at + 8), method = bytes.readUInt16LE(at + 10);
    const compressed = bytes.readUInt32LE(at + 20), uncompressed = bytes.readUInt32LE(at + 24);
    const nameLength = bytes.readUInt16LE(at + 28), extra = bytes.readUInt16LE(at + 30), comment = bytes.readUInt16LE(at + 32);
    const offset = bytes.readUInt32LE(at + 42);
    const name = bytes.subarray(at + 46, at + 46 + nameLength).toString('utf8');
    if (name === wanted) {
      ensure(!(flags & 1) && [0, 8].includes(method) && uncompressed < 8 * 1024 * 1024, 'Unsupported or oversized XLSX entry');
      ensure(offset + 30 <= bytes.length && bytes.readUInt32LE(offset) === 0x04034b50, 'Invalid ZIP local header');
      const start = offset + 30 + bytes.readUInt16LE(offset + 26) + bytes.readUInt16LE(offset + 28);
      ensure(start + compressed <= bytes.length, 'Truncated XLSX entry');
      const source = bytes.subarray(start, start + compressed);
      const content = method === 0 ? source : inflateRawSync(source, { maxOutputLength: 8 * 1024 * 1024 });
      ensure(content.length === uncompressed, 'XLSX uncompressed size mismatch');
      return content.toString('utf8');
    }
    at += 46 + nameLength + extra + comment;
  }
  throw new Error(`XLSX entry missing: ${wanted}`);
}

function xmlText(text) {
  return text.replace(/&#x([0-9a-f]+);|&#([0-9]+);|&(amp|lt|gt|quot|apos);/gi, (_, hex, decimal, named) =>
    hex ? String.fromCodePoint(parseInt(hex, 16)) : decimal ? String.fromCodePoint(Number(decimal))
      : { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" }[named.toLowerCase()]);
}

async function terminalSuite(a, session) {
  const rows = object('ROWS'), audit = object('AUDIT'), fn = object('FN'), proc = object('PROC'), trigger = object('TRG');
  report.objects = [rows, audit, fn, proc, trigger];
  const definitions = [['TRIGGER', trigger], ['PROCEDURE', proc], ['FUNCTION', fn], ['TABLE', audit], ['TABLE', rows]];
  const b = await client(session, 'window-b');
  const c = await client(await login(), 'separate-login');
  await check('three-independent-configured-connections', async () => ({ a: await connect(a), b: await connect(b), c: await connect(c) }));
  await check('create-isolated-innodb-fixtures', async () => {
    await absent(a, [rows, audit]);
    for (const name of [rows, audit]) await sql(a, `CREATE TABLE ${qualified(name)} (ID INT PRIMARY KEY, NOTE VARCHAR(100)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4`);
    return { rows, audit };
  });
  try {
    await check('chinese-dml-and-paging', async () => {
      const values = Array.from({ length: 123 }, (_, i) => `(${i + 1},'中文测试')`).join(',');
      const inserted = await sql(a, `INSERT INTO ${qualified(rows)} VALUES ${values}`);
      ensure(inserted.updateCount === 123, 'Insert did not affect exactly 123 rows');
      const first = await sql(a, `SELECT ID, NOTE FROM ${qualified(rows)} ORDER BY ID`);
      ensure(first.rows.length === 50 && first.hasMore && first.rows[0][1] === '中文测试', 'First page contents differ');
      const last = await a.json(`api/database/terminal/results/${first.id}?page=3`);
      ensure(last.result.rows.length === 23 && !last.result.hasMore && Number(last.result.rows[0][0]) === 101, 'Last page differs');
      const wrongWindow = await b.raw(`api/database/terminal/results/${first.id}?page=2`);
      const wrongSession = await c.raw(`api/database/terminal/results/${first.id}?page=2`);
      ensure(wrongWindow.status === 400 && wrongSession.status === 400, 'Result cursor crossed a window or login session');
      for (const size of [100, 200]) {
        const result = await sql(a, `SELECT ID FROM ${qualified(rows)} ORDER BY ID`, size);
        ensure(result.rows.length === Math.min(size, 123) && result.hasMore === (size < 123), 'Page size was not respected');
      }
      return { first, last: last.result, foreignResultStatuses: [wrongWindow.status, wrongSession.status] };
    });
    await check('transaction-rollback-commit-and-session-isolation', async () => {
      await a.json('api/database/terminal/transaction', 'POST', { autoCommit: false });
      try {
        const dirty = await execute(a, `UPDATE ${qualified(rows)} SET NOTE='待回滚' WHERE ID=1`);
        ensure(dirty.result.status === 'SUCCEEDED' && dirty.connection.transactionDirty, 'Missing dirty transaction state');
        for (const observer of [b, c]) ensure((await sql(observer, `SELECT NOTE FROM ${qualified(rows)} WHERE ID=1`)).rows[0][0] === '中文测试', 'Uncommitted update leaked');
        await a.json('api/database/terminal/rollback', 'POST', {});
        ensure((await sql(a, `SELECT NOTE FROM ${qualified(rows)} WHERE ID=1`)).rows[0][0] === '中文测试', 'Rollback did not restore value');
        await sql(a, `UPDATE ${qualified(rows)} SET NOTE='已提交' WHERE ID=1`);
        const committed = await a.json('api/database/terminal/commit', 'POST', {});
        ensure(!committed.connection.transactionDirty, 'Commit did not clear dirty state');
        for (const observer of [b, c]) ensure((await sql(observer, `SELECT NOTE FROM ${qualified(rows)} WHERE ID=1`)).rows[0][0] === '已提交', 'Committed update is not visible');
        return { rollbackReadback: '中文测试', commitReadback: '已提交', independentObservers: 2 };
      } finally {
        await a.json('api/database/terminal/rollback', 'POST', {});
        await a.json('api/database/terminal/transaction', 'POST', { autoCommit: true });
      }
    });
    await check('terminal-batch-stops-at-native-error', async () => {
      const missing = object('MISSING');
      await absent(a, [missing]);
      const result = await execute(a, `INSERT INTO ${qualified(rows)} VALUES(124,'before-error');\nSELECT * FROM ${qualified(missing)};\nINSERT INTO ${qualified(rows)} VALUES(125,'after-error');`);
      ensure(result.result?.status === 'FAILED' && result.result.statementIndex === 2
        && result.result.statementCount === 3 && result.result.errorCode !== 0 && result.result.errorState, 'Native batch failure was not reported');
      const readback = await sql(a, `SELECT ID FROM ${qualified(rows)} WHERE ID>=124 ORDER BY ID`);
      ensure(readback.rows.length === 1 && Number(readback.rows[0][0]) === 124, 'Batch continued after its first failure');
      return { result: result.result, readback: readback.rows };
    });
    await check('full-xlsx-download-and-independent-sheet-verification', async () => {
      await guard(a);
      const response = successful(await a.raw('api/database/terminal/export', { method: 'POST', timeout: 90000,
        body: { sql: `SELECT ID, NOTE FROM ${qualified(rows)} ORDER BY ID`, name: 'mysql-complete-result' } }), 'xlsx-export');
      const workbook = response.bytes;
      await fs.writeFile(path.join(directory, 'mysql-complete-result.xlsx'), workbook, { flag: 'wx' });
      const sheet = zipEntry(workbook, 'xl/worksheets/sheet1.xml');
      const sheetRows = [...sheet.matchAll(/<row\b[^>]*>([\s\S]*?)<\/row>/g)].map(match =>
        [...match[1].matchAll(/<c\b[^>]*>[\s\S]*?<t\b[^>]*>([\s\S]*?)<\/t>[\s\S]*?<\/c>/g)].map(cell => xmlText(cell[1])));
      ensure(sheetRows.length === 125, 'Workbook does not contain header plus all 124 rows');
      ensure(sheetRows[0][0] === 'ID' && sheetRows[0][1] === 'NOTE', 'Workbook header differs');
      for (let id = 1; id <= 124; id++) {
        const expected = id === 1 ? '已提交' : id === 124 ? 'before-error' : '中文测试';
        ensure(sheetRows[id][0] === String(id) && sheetRows[id][1] === expected, `Workbook row ${id} differs from expected data`);
      }
      return { file: 'mysql-complete-result.xlsx', bytes: workbook.length,
        sha256: crypto.createHash('sha256').update(workbook).digest('hex'), verifiedDataRows: 124 };
    });
    await check('create-and-execute-function-procedure-trigger', async () => {
      const program = statement => sql(a, `DELIMITER $$\n${statement}$$\nDELIMITER ;`);
      await program(`CREATE FUNCTION ${qualified(fn)}(p_value INT) RETURNS INT DETERMINISTIC NO SQL BEGIN RETURN p_value+7; END`);
      await program(`CREATE PROCEDURE ${qualified(proc)}(IN p_id INT) BEGIN INSERT INTO ${qualified(audit)} VALUES(p_id,'过程中文'); END`);
      await program(`CREATE TRIGGER ${qualified(trigger)} AFTER INSERT ON ${qualified(rows)} FOR EACH ROW BEGIN INSERT INTO ${qualified(audit)} VALUES(NEW.ID,'触发器中文'); END`);
      ensure(Number((await sql(a, `SELECT ${qualified(fn)}(5)`)).rows[0][0]) === 12, 'Function result differs');
      await sql(a, `CALL ${qualified(proc)}(2001)`);
      await sql(a, `INSERT INTO ${qualified(rows)} VALUES(1001,'触发器输入')`);
      const result = await sql(a, `SELECT ID, NOTE FROM ${qualified(audit)} ORDER BY ID`);
      ensure(result.rows.length === 2 && result.rows[0][1] === '触发器中文' && result.rows[1][1] === '过程中文', 'Routine or trigger did not execute');
      return result.rows;
    });
    await check('object-tree-is-current-database-only', async () => {
      const tree = await a.json('api/database/terminal/objects');
      ensure(tree.schema === DATABASE, 'Object tree belongs to another database');
      for (const [kind, names] of [['TABLE', [rows, audit]], ['FUNCTION', [fn]], ['PROCEDURE', [proc]], ['TRIGGER', [trigger]]]) {
        const group = tree.groups.find(item => item.key === kind);
        ensure(group && !group.error, `Object category ${kind} failed`);
        for (const name of names) ensure(group.items.some(item => item.name === name), `Object tree omitted ${kind} fixture`);
      }
      for (const item of tree.groups.flatMap(group => group.items)) {
        for (const statement of [item.previewSql, item.exportSql].filter(Boolean)) {
          ensure(statement.includes(`\`${DATABASE}\`.`), 'Object tree generated SQL outside the current database');
        }
      }
      return tree;
    }, false);
    for (const [kind, name] of [['FUNCTION', fn], ['PROCEDURE', proc], ['TRIGGER', trigger]]) {
      await check(`source-${kind.toLowerCase()}`, async () => {
        const result = await a.json(`api/database/terminal/definition?kind=${kind}&name=${encodeURIComponent(name)}`);
        ensure(typeof result.definition === 'string' && result.definition.includes(name)
          && /\bBEGIN\b/i.test(result.definition) && /\bEND\b/i.test(result.definition), 'API did not return complete native object source');
        await saveText(`source-${kind.toLowerCase()}.sql`, result.definition);
        return result;
      }, false);
    }
    await check('cancel-blocked-update-and-preserve-both-transactions', async () => {
      await a.json('api/database/terminal/transaction', 'POST', { autoCommit: false });
      await b.json('api/database/terminal/transaction', 'POST', { autoCommit: false });
      let pending;
      let settled = false;
      let outcome;
      try {
        await sql(a, `UPDATE ${qualified(rows)} SET NOTE='持锁未提交' WHERE ID=1`);
        pending = execute(b, `UPDATE ${qualified(rows)} SET NOTE='不应提交' WHERE ID=1`)
          .then(view => { settled = true; outcome = { view }; return outcome; },
            error => { settled = true; outcome = { error }; return outcome; });
        const deadline = Date.now() + 10000;
        let executing = false;
        while (Date.now() < deadline && !settled) {
          let state;
          try { state = await b.json('api/database/terminal', 'GET', undefined, 5000); }
          catch (error) {
            const dump = execFileSync('ssh', ['-i', KEY, '-p', '2241', '-o', 'BatchMode=yes', 'root@127.0.0.1',
              'sh /home/appuser/capture-auxiliary-threads.sh'], { encoding: 'utf8', timeout: 30000 });
            await saveText('blocked-status-thread-dump.txt', dump);
            report.events.push({ name: 'status-request-timeout-while-sql-blocked', error: String(error.message) });
            throw error;
          }
          if (state.connection?.executing) { executing = true; break; }
          await sleep(100);
        }
        ensure(executing && !settled, 'Second connection was not observed waiting for the held row lock');
        await sleep(300);
        await b.json('api/database/terminal/cancel', 'POST', {}, 8000);
        const completion = await within(pending, 12000, 'Canceled query did not finish while the lock remained held');
        await saveText('cancel-observation.json', JSON.stringify(completion, null, 2));
        ensure(!completion.error, `Cancel returned an HTTP error: ${completion.error?.message}`);
        const result = completion.view.result;
        ensure(result?.status === 'FAILED' && result.canceled
          && (result.errorState || result.errorCode || result.message), 'Driver did not report an actually canceled query');
        return { result, lockWasStillHeldAtCompletion: true };
      } finally {
        // Releasing A unblocks B even if cancellation failed; B is never committed.
        await a.json('api/database/terminal/rollback', 'POST', {});
        if (pending) await within(pending, 15000, 'Blocked update still pending after releasing test lock');
        await b.json('api/database/terminal/rollback', 'POST', {});
        await a.json('api/database/terminal/transaction', 'POST', { autoCommit: true });
        await b.json('api/database/terminal/transaction', 'POST', { autoCommit: true });
        ensure((await sql(c, `SELECT NOTE FROM ${qualified(rows)} WHERE ID=1`)).rows[0][0] === '已提交', 'Cancellation test changed committed data');
      }
    }, false);
    await check('disconnect-one-window-keeps-other-sessions-connected', async () => {
      await b.json('api/database/terminal/disconnect', 'POST', {}); b.connected = false;
      for (const observer of [a, c]) ensure(Number((await sql(observer, `SELECT COUNT(*) FROM ${qualified(rows)}`)).rows[0][0]) === 125,
        'Disconnecting one window affected another session');
      return { disconnectedWindow: 'window-b', unaffectedConnections: 2 };
    }, false);
  } finally { await cleanup(a, definitions); }
}

async function fixture(name, scripts, schemaFile) {
  // Same host-side built-in SQLite API as create-updtab-fixture.mjs; no packages.
  const { DatabaseSync } = await import('node:sqlite');
  await fs.access(schemaFile);
  const source = new DatabaseSync(schemaFile, { readOnly: true });
  let schema;
  try {
    schema = source.prepare("SELECT sql FROM sqlite_master WHERE type='table' AND name='Update1'").get()?.sql;
    ensure(schema, 'Existing fixture has no Update1 schema');
    const columns = source.prepare('PRAGMA table_info(Update1)').all().map(column => column.name);
    ensure(JSON.stringify(columns) === JSON.stringify(['Sql_ID', 'Sql_Type', 'Sql_Name', 'Sql_Ver', 'Sql_Con', 'Sql_Date', 'md5code']),
      'Existing Update1 schema differs; inspect it rather than guessing');
  } finally { source.close(); }
  const file = path.join(directory, name);
  const reserve = await fs.open(file, 'wx'); await reserve.close();
  const database = new DatabaseSync(file);
  try {
    database.exec(schema);
    const insert = database.prepare('INSERT INTO Update1(Sql_ID,Sql_Type,Sql_Name,Sql_Ver,Sql_Con,Sql_Date,md5code) VALUES(?,?,?,?,?,?,?)');
    database.exec('BEGIN');
    for (const [index, script] of scripts.entries()) {
      insert.run(index + 1, script.type, script.name, '', script.sql, '2026-10-15 00:00:01.000',
        crypto.createHash('md5').update(script.sql, 'utf8').digest('base64'));
    }
    database.exec('COMMIT');
    ensure(Number(database.prepare('SELECT COUNT(*) AS n FROM Update1').get().n) === scripts.length, 'SQLite fixture row count differs');
  } finally { database.close(); }
  const bytes = await fs.readFile(file);
  return { file, bytes, sha256: crypto.createHash('sha256').update(bytes).digest('hex'), schema, scripts };
}

async function upload(c, input) {
  await guard(c);
  // Local evidence keeps its descriptive name; the public API requires UpdTabSql.db.
  const session = await c.json('api/database/upgrade/upload/init', 'POST', { name: 'UpdTabSql.db', size: input.bytes.length });
  let complete = false;
  try {
    for (let offset = 0; offset < input.bytes.length; offset += 1024 * 1024) {
      successful(await c.raw(`api/database/upgrade/upload/${encodeURIComponent(session.id)}/chunk?offset=${offset}`, {
        method: 'POST', binary: true, body: input.bytes.subarray(offset, offset + 1024 * 1024),
      }), 'upgrade-chunk');
    }
    const result = await c.json(`api/database/upgrade/upload/${encodeURIComponent(session.id)}/complete`, 'POST', {}, 120000);
    complete = true;
    ensure(result.file?.valid && result.file.scriptCount === input.scripts.length && result.file.sha256 === input.sha256,
      'Published fixture inspection/hash differs');
    return result;
  } finally {
    if (!complete) await c.json(`api/database/upgrade/upload/${encodeURIComponent(session.id)}/cancel`, 'POST', {}).catch(() => {});
  }
}

async function runUpgrade(c, mode, expectedHash, label) {
  await guard(c);
  const before = await c.json('api/database/upgrade');
  ensure(before.job?.status !== 'RUNNING' && before.file?.sha256 === expectedHash, 'Upgrade file was replaced or another task is running');
  const started = await c.json('api/database/upgrade/start', 'POST', {
    mode, begin: '2026-10-14 00:00:00', end: '2026-10-16 00:00:00',
  });
  const id = started.job?.id;
  ensure(id && started.job.mode === mode, 'Upgrade did not return the requested job');
  const deadline = Date.now() + 600000;
  let job;
  while (Date.now() < deadline) {
    const view = await c.json('api/database/upgrade');
    ensure(view.job?.id === id && view.file?.sha256 === expectedHash, 'Another upgrade replaced the observed task');
    job = view.job;
    if (job.status !== 'RUNNING' && job.fullLogAvailable) {
      await saveText(`${label}.json`, JSON.stringify(job, null, 2));
      const log = successful(await c.raw(`api/database/upgrade/jobs/${encodeURIComponent(id)}/log`), 'upgrade-log');
      await saveText(`${label}.log`, log.bytes.toString('utf8'));
      return { job, log: log.bytes.toString('utf8') };
    }
    await sleep(1000);
  }
  report.events.push({ name: 'upgrade-observation-timeout', jobId: id, jobMayStillBeRunning: true });
  throw new Error('Upgrade observation timed out; no task resubmission or fixture deletion was attempted');
}

async function upgradeSuite(c, schemaFile) {
  await check('upgrade-target-and-configured-terminal', () => connect(c));
  const table = object('UPGRADE'), excluded = object('DM_EXCLUDED');
  const failed = object('FAILURE'), missing = object('NATIVE_MISSING');
  report.objects = [table, excluded, failed, missing];
  const successScripts = [
    { type: 'mysql', name: 'mysql-01-create.sql', sql: `CREATE TABLE ${qualified(table)}(ID INT PRIMARY KEY, NOTE VARCHAR(100)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;` },
    { type: 'mysql', name: 'mysql-02-insert.sql', sql: `INSERT INTO ${qualified(table)} VALUES(1,'升级脚本中文');` },
    { type: 'mysql', name: 'mysql-03-update.sql', sql: `UPDATE ${qualified(table)} SET NOTE='升级完成' WHERE ID=1;` },
    { type: 'dm', name: 'dm-must-not-run.sql', sql: `CREATE TABLE ${qualified(excluded)}(ID INT);` },
  ];
  const failureScripts = [
    { type: 'mysql', name: 'mysql-failure-01-create.sql', sql: `CREATE TABLE ${qualified(failed)}(ID INT PRIMARY KEY, NOTE VARCHAR(100)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;` },
    { type: 'mysql', name: 'mysql-failure-02-before.sql', sql: `INSERT INTO ${qualified(failed)} VALUES(1,'错误前');` },
    { type: 'mysql', name: 'mysql-failure-03-native-error.sql', sql: `INSERT INTO ${qualified(missing)} VALUES(1);` },
    { type: 'mysql', name: 'mysql-failure-04-after.sql', sql: `INSERT INTO ${qualified(failed)} VALUES(2,'错误后仍执行');` },
    { type: 'dm', name: 'dm-failure-must-not-run.sql', sql: `CREATE TABLE ${qualified(excluded)}(ID INT);` },
  ];
  let success;
  await check('read-existing-update1-schema-and-generate-mysql-fixtures', async () => {
    const input = await fixture('UpdTabSql.MySQL.db', successScripts, schemaFile);
    const failure = await fixture('UpdTabSql.MySQL.failure.db', failureScripts, schemaFile);
    success = input;
    report.fixture = { schemaSource: schemaFile, schema: input.schema, success: { file: path.basename(input.file), sha256: input.sha256 },
      failure: { file: path.basename(failure.file), sha256: failure.sha256 }, scripts: successScripts, failureScripts };
    return report.fixture;
  });
  await check('upgrade-preflight-does-not-execute-ddl', async () => {
    const state = await c.json('api/database/upgrade');
    ensure(state.job?.status !== 'RUNNING', 'Auxiliary upgrade is already running');
    await absent(c, [table, excluded, failed, missing]);
    await upload(c, success);
    const result = await runUpgrade(c, 'PREFLIGHT', success.sha256, 'mysql-success-preflight');
    ensure(result.job.status === 'SUCCEEDED' && result.job.candidateScripts === 3, 'MySQL preflight candidates/status differ');
    await absent(c, [table, excluded]);
    return result;
  });
  await check('runner-executes-mysql-and-excludes-dm', async () => {
    const result = await runUpgrade(c, 'EXECUTE', success.sha256, 'mysql-success-execute');
    ensure(result.job.status === 'SUCCEEDED' && result.job.candidateScripts === 3
      && result.job.okCount === 3 && result.job.failedCount === 0, 'Native MySQL fixture did not execute all three scripts');
    const readback = await sql(c, `SELECT ID, NOTE FROM ${qualified(table)} ORDER BY ID`);
    ensure(readback.rows.length === 1 && Number(readback.rows[0][0]) === 1 && readback.rows[0][1] === '升级完成', 'Upgrade readback differs');
    await absent(c, [excluded]);
    return { ...result, readback: readback.rows };
  });
  await check('runner-native-failure-list-and-continue-on-error', async () => {
    const file = path.join(directory, 'UpdTabSql.MySQL.failure.db');
    const bytes = await fs.readFile(file);
    const input = { file, bytes, sha256: crypto.createHash('sha256').update(bytes).digest('hex'), scripts: failureScripts };
    await upload(c, input);
    const preflight = await runUpgrade(c, 'PREFLIGHT', input.sha256, 'mysql-failure-preflight');
    ensure(preflight.job.status === 'SUCCEEDED' && preflight.job.candidateScripts === 4, 'Failure fixture did not preflight as four MySQL candidates');
    await absent(c, [failed, missing, excluded]);
    const result = await runUpgrade(c, 'EXECUTE', input.sha256, 'mysql-failure-execute');
    ensure(result.job.status === 'FAILED' && result.job.errorCategory === 'SCRIPT' && result.job.candidateScripts === 4
      && result.job.failedCount === 1 && result.job.okCount === 3, 'Runner did not distinguish native script failure from tool failure');
    const readback = await sql(c, `SELECT ID, NOTE FROM ${qualified(failed)} ORDER BY ID`);
    ensure(readback.rows.length === 2 && Number(readback.rows[1][0]) === 2 && readback.rows[1][1] === '错误后仍执行',
      'Runner did not follow its continue-on-error strategy');
    await absent(c, [missing, excluded]);
    const download = successful(await c.raw(`api/database/upgrade/jobs/${encodeURIComponent(result.job.id)}/failures`), 'native-failure-list');
    const text = download.bytes.toString('utf8');
    await saveText('mysql-native-failures.txt', text);
    const all = text + '\n' + result.log + '\n' + JSON.stringify(result.job.failures);
    ensure(all.includes(missing) && /1146|42S02|doesn.t exist|does not exist/i.test(all), 'Failure evidence omitted the native MySQL missing-table error');
    ensure(result.job.failures.length === 1 && result.job.failures[0].includes('mysql-failure-03-native-error.sql'), 'Failure list did not identify the expected script');
    return { ...result, readback: readback.rows, nativeFailureFile: 'mysql-native-failures.txt' };
  });
  await cleanup(c, [['TABLE', failed], ['TABLE', table]]);
}

async function main() {
  ensure(['bind', 'terminal-suite', 'upgrade-suite'].includes(action), 'Usage: mysql-acceptance.mjs bind|terminal-suite|upgrade-suite [--schema-db path]');
  let schemaFile = DEFAULT_SCHEMA;
  if (arguments_.length) {
    ensure(action === 'upgrade-suite' && arguments_.length === 2 && arguments_[0] === '--schema-db'
      && path.isAbsolute(arguments_[1]), 'Only upgrade-suite accepts --schema-db followed by an absolute existing SQLite path');
    schemaFile = arguments_[1];
  }
  await fs.mkdir(directory, { recursive: true }); evidenceReady = true;
  report.evidenceDirectory = directory;
  await check('console-ready-and-existing-secondary-unlock', async () => {
    const deadline = Date.now() + 120000;
    let ready = false;
    while (Date.now() < deadline) {
      try { if ((await http('api/bootstrap', { timeout: 3000 })).ok) { ready = true; break; } }
      catch { /* Only readiness GETs are retried, never writes. */ }
      await sleep(1000);
    }
    ensure(ready, 'Auxiliary console did not become ready');
    secondaryPassword = crypto.createHash('sha256').update(await fs.readFile(KEY)).digest('base64url');
    secrets.add(secondaryPassword);
    const session = await login();
    const a = await client(session, 'window-a');
    authentication = { session, a };
    return { ready: true, existingSecondaryPasswordAccepted: true };
  });
  const { session, a } = authentication;
  if (action === 'bind') await bind(a);
  else if (action === 'terminal-suite') await terminalSuite(a, session);
  else await upgradeSuite(a, schemaFile);
}

try {
  await main();
} catch (error) {
  report.error = clean(String(error?.message ?? error));
  if (!report.cases.some(item => item.status === 'FAIL')) {
    report.cases.push({ name: 'action', status: 'FAIL', error: report.error });
    console.log('FAIL action');
  }
} finally {
  for (const c of clients.slice().reverse()) {
    if (c.connected) {
      await check(`disconnect-${c.label}`, async () => {
        const state = await c.json('api/database/terminal');
        if (!state.connection.autoCommit) await c.json('api/database/terminal/rollback', 'POST', {});
        const disconnected = await c.json('api/database/terminal/disconnect', 'POST', {});
        ensure(!disconnected.connection.connected, 'Connection remained open');
        c.connected = false;
        return { disconnected: true };
      }, false);
    }
    await check(`lock-${c.label}`, async () => {
      const response = await c.raw('api/security/lock', { method: 'POST', body: { windowId: c.windowId } });
      ensure(response.ok, `Window lock failed: HTTP ${response.status}`);
      return { locked: true };
    }, false);
  }
  report.finishedAt = new Date().toISOString();
  report.status = report.error || report.cases.some(item => item.status === 'FAIL') ? 'FAILED' : 'PASSED';
  await saveReport();
  console.log(`${report.status === 'PASSED' ? 'PASS' : 'FAIL'} ${action ?? 'action'}`);
  if (report.status !== 'PASSED') process.exitCode = 1;
}
