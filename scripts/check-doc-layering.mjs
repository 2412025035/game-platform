#!/usr/bin/env node
/**
 * 文档分层与归档守卫。
 * 规则见 docs/rules.md §1、§6；用法：node scripts/check-doc-layering.mjs [--root=...]
 *
 * 目的：把「已完成规划与历史证据迁出 docs/」固化为可执行约束，防止后续
 * 会话把 done/、history/、reports/ 重新放回 docs/ 导致默认扫描重复读取。
 *
 * 校验项：
 *  1. docs/ 下不得存在 done、history、reports 目录，也不得存在 plan-done.md；
 *  2. archive/ 下必须具备 plans/done、plans/plan-done.md、history/plan-status.md、reports/；
 *  3. 全仓（不含 platform-results/ 等快照）不得再出现旧归档路径前缀（由分段常量拼接，避免自匹配）；
 *  4. archive/history/plan-status.md 自 2026-12-28 起只读冻结，记录基线哈希。
 *
 * 退出码：0 = 通过；1 = 违反分层。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const rootArg = process.argv.find((a) => a.startsWith('--root='));
const root = rootArg ? path.resolve(rootArg.slice('--root='.length)) : path.resolve(scriptDir, '..');
const errors = [];
const addError = (msg) => errors.push(msg);
const rel = (p) => path.relative(root, p).split(path.sep).join('/');

const EXCLUDED_DIRS = new Set([
  '.git', '.idea', '.workbuddy', '.screenshots', 'node_modules', 'target',
  'platform-results', 'dist', 'h5-dist',
]);
const TEXT_EXTS = new Set(['.md', '.java', '.xml', '.json', '.ts', '.js', '.mjs', '.ps1',
  '.yml', '.yaml', '.properties', '.sql', '.txt', '.bat', '.sh', '.cmd']);

const D = 'docs';
const P = 'plans';
const forbidden = [
  [D, P, 'done'].join('/'),
  [D, 'history'].join('/'),
  [D, 'reports'].join('/'),
  [D, P, 'plan-done.md'].join('/'),
];
for (const f of forbidden) {
  if (fs.existsSync(path.join(root, f))) addError(`禁止的旧归档路径复活：${f}`);
}
for (const required of [
  'archive/plans/done', 'archive/plans/plan-done.md',
  'archive/module-docs/README.md',
  'archive/history/plan-status.md', 'archive/reports',
]) {
  if (!fs.existsSync(path.join(root, required))) addError(`归档路径缺失：${required}`);
}

const LEGACY_RE = new RegExp(`(?:${forbidden.map((f) => f.replace(/\./g, '\\.')).join('|')})`, 'g');
const FROZEN = path.join(root, 'archive', 'history', 'plan-status.md');
const FROZEN_BASELINE = '5c65423a93c3be3a8ec917011e69d086acbe7c98c0b12f31eecfc39c70d796c2';

function walk(dir, out = []) {
  let entries;
  try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return out; }
  for (const entry of entries) {
    if (EXCLUDED_DIRS.has(entry.name)) continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walk(full, out);
    else if (entry.isFile() && TEXT_EXTS.has(path.extname(entry.name))) out.push(full);
  }
  return out;
}

for (const file of walk(root)) {
  if (rel(file) === 'scripts/check-doc-layering.mjs') continue; // 脚本自身含规则常量
  let text;
  try { text = fs.readFileSync(file, 'utf8'); } catch { continue; }
  for (const match of text.matchAll(LEGACY_RE)) {
    addError(`旧归档路径残留 ${rel(file)} -> ${match[0]}`);
  }
}

if (fs.existsSync(FROZEN)) {
  const hash = createHash('sha256').update(fs.readFileSync(FROZEN)).digest('hex');
  if (hash !== FROZEN_BASELINE) {
    addError(`archive/history/plan-status.md 自 2026-12-28 冻结后被修改（当前 ${hash}，基线 ${FROZEN_BASELINE}）`);
  }
}

// 薄索引体量守卫（docs/rules.md §6.6）：证据单一出处，索引不得膨胀成证据库
const DONE_INDEX = path.join(root, 'archive', 'plans', 'plan-done.md');
if (fs.existsSync(DONE_INDEX)) {
  const text = fs.readFileSync(DONE_INDEX, 'utf8');
  if (Buffer.byteLength(text) > 64 * 1024) addError('archive/plans/plan-done.md 超过 64 KB，须瘦身');
  for (const line of text.split(/\r?\n/)) {
    if (!line.startsWith('| `archive/plans/done/')) continue;
    const bytes = Buffer.byteLength(line);
    if (bytes > 250) addError(`archive/plans/plan-done.md 单行超过 250 B (${bytes})：${line.slice(0, 90)}…`);
  }
}

if (errors.length) {
  console.error(`check-doc-layering: ${errors.length} 个错误`);
  for (const e of errors.slice(0, 80)) console.error(`  - ${e}`);
  if (errors.length > 80) console.error(`  ... 其余 ${errors.length - 80} 条略`);
  process.exitCode = 1;
} else {
  console.log('check-doc-layering: 通过（docs/ 与 archive/ 分层清晰，无旧归档路径残留，历史登记表只读）');
}
