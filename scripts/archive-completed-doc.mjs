#!/usr/bin/env node
/**
 * 收口自动化：把已完成并验收的规划文档归档到 archive/plans/done/，
 * 同步薄索引、全仓路径引用，并运行双文档守卫。
 *
 * 用法：
 *   node scripts/archive-completed-doc.mjs <docs/plans/todo/foo.md> [选项]
 *   node scripts/archive-completed-doc.mjs foo.md --type="规划 + 实施" --date=2026-12-29 --evidence=archive/reports/xxx.md
 *
 * 选项：
 *   --type=<文本>       索引「类型」列，默认从文档头推断或「规划 / 设计」
 *   --date=YYYY-MM-DD   完成日期，默认今天
 *   --evidence=<路径>   证据入口（done 文档内验收章节或 archive/reports/ 路径；默认 done 文档自身）
 *   --force             跳过「文档头已声明完成」检查
 *   --dry-run           只输出将要做的改动，不写盘
 *
 * 前提：文档头或调用方必须已声明「已完成并验收」；本脚本不判定验收，只执行机械收口。
 * 不删除原文件、不改写归档正文（移入 archive/ 后视为只读）。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(scriptDir, '..');
const rootRel = (p) => path.relative(root, p).split(path.sep).join('/');

const args = process.argv.slice(2);
const positional = args.filter((a) => !a.startsWith('--'));
const opt = (name, fallback = '') => {
  const hit = args.find((a) => a.startsWith(`--${name}=`));
  return hit ? hit.slice(name.length + 3) : fallback;
};
const dryRun = args.includes('--dry-run');

if (positional.length !== 1) {
  console.error('用法：node scripts/archive-completed-doc.mjs <文档名或路径> [--type=...] [--date=YYYY-MM-DD] [--evidence=...] [--dry-run]');
  process.exit(1);
}

const input = positional[0].replace(/\\/g, '/');
const name = path.basename(input);
const OLD = ['docs', 'plans', 'todo'].join('/');
const NEW = ['archive', 'plans', 'done'].join('/');
const srcRel = input.includes('/') ? input : `${OLD}/${name}`;
const srcAbs = path.join(root, srcRel);
const destRel = `${NEW}/${name}`;
const destAbs = path.join(root, destRel);
const doneIndexRel = ['archive', 'plans', 'plan-done.md'].join('/');
const activeIndexRel = ['docs', 'plans', 'plan-active.md'].join('/');

function fail(msg) { console.error('archive-completed-doc: ' + msg); process.exit(1); }
if (!fs.existsSync(srcAbs)) fail(`源文档不存在：${srcRel}`);
if (fs.existsSync(destAbs)) fail(`归档目标已存在：${destRel}`);
if (fs.statSync(srcAbs).isDirectory()) fail(`不是文件：${srcRel}`);
const content = fs.readFileSync(srcAbs, 'utf8');
const force = args.includes('--force');
if (!force && !/已完成并验收|✅\s*已交付|已收口/.test(content)) {
  fail(`文档头未声明「已完成并验收」/「✅ 已交付」/「已收口」，请先更新文档头再归档（或显式 --force）：${srcRel}`);
}

const date = opt('date', new Date().toISOString().slice(0, 10));
if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) fail(`日期格式须为 YYYY-MM-DD：${date}`);
const type = opt('type', (content.match(/^\s*>\s*类型[：:]\s*(.+)$/m) || [])[1]?.trim() || '规划 / 设计');
const evidence = opt('evidence', destRel);
const evidenceCell = evidence.split(',').map((e) => '`' + e.trim() + '`').join(' / ');

const EXCLUDED_DIRS = new Set([
  '.git', '.idea', '.workbuddy', '.screenshots', 'node_modules', 'target',
  'platform-results', 'dist', 'h5-dist',
]);
const TEXT_EXTS = new Set(['.md', '.java', '.xml', '.json', '.ts', '.js', '.mjs', '.ps1',
  '.yml', '.yaml', '.properties', '.sql', '.txt', '.bat', '.sh', '.cmd']);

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

const oldRefRe = new RegExp(`${OLD}/${name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}`, 'g');
const FROZEN_HISTORY_REL = ['archive', 'history', 'plan-status.md'].join('/');
const refChanges = [];
for (const file of walk(root)) {
  const relFile = rootRel(file);
  if (relFile === rootRel(path.join(scriptDir, 'check-doc-layering.mjs'))) continue;
  // 活动索引的登记行由下方单独删除，不能被全仓路径改写用旧快照写回；
  // 冻结的历史登记表也不能被改写（哈希守卫会失败）。
  if (relFile === activeIndexRel || relFile === FROZEN_HISTORY_REL) continue;
  let text;
  try { text = fs.readFileSync(file, 'utf8'); } catch { continue; }
  const updated = text.replace(oldRefRe, destRel);
  if (updated !== text) refChanges.push({ rel: relFile, text, updated });
}

const doneIndexPath = path.join(root, doneIndexRel);
const activeIndexPath = path.join(root, activeIndexRel);
const row = `| \`${destRel}\` | ${type} | ${date} | ${evidenceCell} |\n`;
let doneIndex = fs.readFileSync(doneIndexPath, 'utf8');
if (doneIndex.includes(destRel)) fail(`索引已存在该文档：${doneIndexRel}`);
if (!doneIndex.includes('| 文档 | 类型 | 完成日期 | 证据入口 |')) {
  fail(`${doneIndexRel} 不是薄索引格式（4 列），请先完成存量迁移`);
}
const doneUpdated = doneIndex.trimEnd() + '\n' + row;
let activeIndex = fs.readFileSync(activeIndexPath, 'utf8');
const activeLineRe = new RegExp(`^.*${OLD}/${name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}.*\\r?\\n`, 'm');
const activeUpdated = activeIndex.replace(activeLineRe, '');

console.log(`archive-completed-doc: ${srcRel} -> ${destRel}`);
console.log(`  类型=${type}  日期=${date}  证据=${evidence}`);
console.log(`  全仓路径改写：${refChanges.length} 个文件`);
console.log(`  索引：${doneIndexRel} +1 行，${activeIndexRel} ${activeUpdated !== activeIndex ? '-1 行' : '0 行（原本无登记行）'}`);

if (dryRun) { console.log('  --dry-run：未写盘'); process.exit(0); }

fs.renameSync(srcAbs, destAbs);
fs.writeFileSync(doneIndexPath, doneUpdated);
if (activeUpdated !== activeIndex) fs.writeFileSync(activeIndexPath, activeUpdated);
for (const c of refChanges) fs.writeFileSync(path.join(root, c.rel), c.updated);

const node = process.execPath;
for (const script of ['check-doc-links.mjs', 'check-doc-layering.mjs']) {
  try {
    console.log(execFileSync(node, [path.join(scriptDir, script)], { cwd: root, encoding: 'utf8' }).trim());
  } catch (e) {
    fail(`${script} 校验失败：\n${e.stdout || ''}${e.stderr || ''}`);
  }
}
console.log('archive-completed-doc: 收口完成');
