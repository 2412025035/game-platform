#!/usr/bin/env node
/**
 * 数据库文档表清单覆盖守卫。
 * 规则见 docs/rules.md §6 与 docs/reference/database-schema.md §4（表清单索引）。
 *
 * 目的：`db/schema/**\/*.sql` 里每个 `CREATE TABLE` 都必须在数据库文档
 * （入口 `docs/reference/database-schema.md` 或 `docs/reference/database/*.md`）里
 * 以 `表名` 形式出现；新增表只改 SQL 不改文档会在这里失败，保证「表清单与 schema 对齐」。
 *
 * 用法：node scripts/check-db-doc-coverage.mjs [--root=...]
 * 退出码：0 = 通过；1 = 有表未进文档或文档目录缺失。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const rootArg = process.argv.find((a) => a.startsWith('--root='));
const root = rootArg ? path.resolve(rootArg.slice('--root='.length)) : path.resolve(scriptDir, '..');

const SCHEMA_DIR = path.join(root, 'db', 'schema');
const ENTRY = path.join(root, 'docs', 'reference', 'database-schema.md');
const DETAIL_DIR = path.join(root, 'docs', 'reference', 'database');

const errors = [];

function sqlFiles(dir, out = []) {
  let entries;
  try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return out; }
  for (const entry of entries) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) sqlFiles(full, out);
    else if (entry.isFile() && entry.name.endsWith('.sql')) out.push(full);
  }
  return out;
}

let docText = '';
if (!fs.existsSync(ENTRY)) {
  errors.push('缺少入口文档 docs/reference/database-schema.md');
} else {
  docText += fs.readFileSync(ENTRY, 'utf8');
}
if (fs.existsSync(DETAIL_DIR)) {
  for (const name of fs.readdirSync(DETAIL_DIR)) {
    if (name.endsWith('.md')) docText += `\n${fs.readFileSync(path.join(DETAIL_DIR, name), 'utf8')}`;
  }
} else {
  errors.push('缺少按库表清单目录 docs/reference/database/');
}
docText = docText.toLowerCase();

const files = sqlFiles(SCHEMA_DIR);
if (files.length === 0) errors.push('db/schema/ 下没有 .sql 文件');

let total = 0;
for (const file of files) {
  const sql = fs.readFileSync(file, 'utf8');
  const tables = [...sql.matchAll(/CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?`([A-Za-z0-9_]+)`/gi)]
    .map((m) => m[1]);
  total += tables.length;
  const missing = tables.filter((t) => !docText.includes('`' + t.toLowerCase() + '`'));
  if (missing.length > 0) {
    errors.push(`${path.relative(root, file).split(path.sep).join('/')} 的表未进数据库文档：${missing.join(', ')}`);
  }
}

if (errors.length > 0) {
  console.error(`check-db-doc-coverage: ${errors.length} 个错误`);
  for (const e of errors.slice(0, 40)) console.error(`  - ${e}`);
  process.exitCode = 1;
} else {
  console.log(`check-db-doc-coverage: 通过（${total} 张表均已在数据库文档列出）`);
}
