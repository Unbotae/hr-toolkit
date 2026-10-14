import fs from 'node:fs/promises';
import crypto from 'node:crypto';
import { execFileSync } from 'node:child_process';

const base = 'http://127.0.0.1:18195/hr-toolkit/';
const directory = '/home/appuser/hr-toolkit-aux/work/uploads';
const name = `upload-crash-${Date.now()}.txt`;
const output = `E:/hr-toolkit-lab/results-20261015/${name}.json`;
const key = 'E:/hr-toolkit-lab/acceptance-ssh-20261015';
const password = crypto.createHash('sha256').update(await fs.readFile(key)).digest('base64url');
let headers;
const ensure = (value, message) => { if (!value) throw new Error(message); };
async function raw(route, method = 'GET', body, binary = false) {
  return fetch(base + route, { method, headers: { ...headers,
    'Content-Type': binary ? 'application/octet-stream' : 'application/json' },
    ...(body === undefined ? {} : { body: binary ? body : JSON.stringify(body) }), signal: AbortSignal.timeout(180000) });
}
async function json(route, method, body, binary = false) {
  const response = await raw(route, method, body, binary);
  ensure(response.ok, `${route}: HTTP ${response.status}`);
  return response.json();
}
async function login() {
  headers = {};
  const response = await raw('api/auth/login', 'POST', { username: 'admin', password: 'admin' });
  ensure(response.ok, 'Auxiliary login rejected');
  const session = await response.json();
  headers = { Cookie: response.headers.get('set-cookie').split(';')[0], 'X-CSRF-Token': session.csrfToken,
    'X-Browser-Window-Id': 'file-crash-acceptance' };
  const grant = await json('api/security/unlock', 'POST', { windowId: 'file-crash-acceptance', password });
  headers['X-Unlock-Token'] = grant.unlockToken;
}
const ssh = command => execFileSync('ssh', ['-i', key, '-p', '2241', '-o', 'BatchMode=yes',
  'root@127.0.0.1', command], { encoding: 'utf8', timeout: 120000 });
await login();
const original = Buffer.from('original-complete-file');
let upload = await json('api/files/upload/init', 'POST', { directory, name, size: original.length, overwrite: false });
await json(`api/files/upload/${upload.id}/chunk?offset=0`, 'POST', original, true);
await json(`api/files/upload/${upload.id}/complete`, 'POST', {});
ensure((await raw('api/files/upload/init', 'POST', { directory, name, size: 100, overwrite: false })).status === 400,
  'Existing file was overwritten without confirmation');
upload = await json('api/files/upload/init', 'POST', { directory, name, size: 100, overwrite: true });
await json(`api/files/upload/${upload.id}/chunk?offset=0`, 'POST', Buffer.from('partial'), true);
let download = await raw('api/files/download?path=' + encodeURIComponent(directory + '/' + name));
ensure(Buffer.from(await download.arrayBuffer()).equals(original), 'Partial upload replaced the complete original');
ssh('sh /home/appuser/crash-auxiliary-console.sh');
ssh('sh /home/appuser/start-auxiliary-console.sh');
let ready = false;
for (let n = 0; n < 120; n++) {
  try { if ((await raw('api/bootstrap')).ok) { ready = true; break; } } catch { /* Cold VM startup. */ }
  await new Promise(resolve => setTimeout(resolve, 1000));
}
ensure(ready, 'Auxiliary console did not recover');
await login();
download = await raw('api/files/download?path=' + encodeURIComponent(directory + '/' + name));
const originalPreserved = Buffer.from(await download.arrayBuffer()).equals(original);
const listing = await json('api/files?path=' + encodeURIComponent(directory));
const residual = listing.entries.some(entry => entry.name === `.hr-upload-${upload.id}.part`);
const journal = await json('api/files?path=' + encodeURIComponent('/home/appuser/hr-toolkit-aux/work/file-transfers/active-uploads'));
const journalRemoved = !journal.entries.some(entry => entry.name === upload.id + '.json');
const records = await json('api/records?keyword=' + encodeURIComponent(name) + '&pageSize=100');
const interrupted = records.records.find(record => record.result === 'INTERRUPTED'
  && record.parameters.uploadId === upload.id && record.target === directory + '/' + name);
ensure(interrupted?.logAvailable, 'Restart cleanup did not leave its INTERRUPTED execution record and log');
const recordLog = await raw('api/records/' + interrupted.id + '/log');
ensure(recordLog.ok && (await recordLog.text()).includes('残片已清理'), 'Interrupted upload log did not confirm cleanup');
await fs.writeFile(output, JSON.stringify({ directory, name, uploadId: upload.id, originalPreserved,
  partialRemovedAfterCrash: !residual, journalRemoved, auditRecordId: interrupted.id,
  auditStatus: interrupted.result, checkedAt: new Date().toISOString() }, null, 2));
ensure(originalPreserved, 'Crash damaged the original complete file');
ensure(!residual, 'Crash left the recorded incomplete upload fragment on disk');
ensure(journalRemoved, 'Recovered completed cleanup left its active registry marker');
console.log('PASS file overwrite confirmation, atomic publication, crash cleanup');
