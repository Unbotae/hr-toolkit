import { DatabaseSync } from 'node:sqlite';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

const target = process.argv[2] || 'E:/hr-toolkit-lab/results-20261015/upgrade-fixture-v2/UpdTabSql.db';
fs.mkdirSync(path.dirname(target), { recursive: true });
if (fs.existsSync(target)) throw new Error('Acceptance fixture already exists; preserve it rather than overwrite');
const database = new DatabaseSync(target);
database.exec(`CREATE TABLE Update1(Sql_ID INTEGER PRIMARY KEY, Sql_Type NVARCHAR(255), Sql_Name NVARCHAR(255),
  Sql_Ver NVARCHAR(255), Sql_Con TEXT, Sql_Date DATETIME NOT NULL, md5code NVARCHAR(50))`);
const insert = database.prepare('INSERT INTO Update1 VALUES(?,?,?,?,?,?,?)');
const scripts = [
  ['dm', 'acceptance-01-create.sql', 'CREATE TABLE HR_TOOLKIT_UPD_ACCEPT(ID INT PRIMARY KEY, NOTE VARCHAR(100));'],
  ['dm', 'acceptance-02-insert.sql', "INSERT INTO HR_TOOLKIT_UPD_ACCEPT VALUES(1,'升级脚本中文');"],
  ['dm', 'acceptance-03-update.sql', "UPDATE HR_TOOLKIT_UPD_ACCEPT SET NOTE='升级完成' WHERE ID=1;"],
  ['mysql', 'acceptance-mysql-not-selected.sql', 'SELECT * FROM HR_TOOLKIT_NO_SUCH_MYSQL_TABLE;'],
];
scripts.forEach(([type, name, sql], index) => insert.run(index + 1, type, name, '', sql,
  '2026-10-15 00:00:01.000', crypto.createHash('md5').update(sql).digest('base64')));
database.close();
console.log(JSON.stringify({ target, scripts: scripts.length, note: 'Isolated test objects only; not a standard business upgrade acceptance.' }));
