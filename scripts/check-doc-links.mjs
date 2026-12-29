#!/usr/bin/env node
/**
 * 文档规划索引与仓库根路径引用校验。
 * 规则见 docs/rules.md；用法：node scripts/check-doc-links.mjs [--root=...]
 *
 * 校验项：
 *  1. docs/plans/{todo,done}、archive/module-docs/ 与索引双向覆盖，无悬空路径；
 *  2. 活动源码树中的「仓库根文档路径」（docs/…、archive/…、<module>/docs/…）存在，
 *     排除模块内相对路径（如 engine/docs 文件里的 docs/01-...md）、../ 相对路径与冻结的 archive/history/；
 *     反斜杠形式（docs\… 等）直接报错；
 *  3. 入口文档均指向 docs/rules.md，且不再引用已删除的 .trae/rules/plan-status-registration.md。
 *
 * 退出码：0 = 通过；1 = 存在错误。存量断链可分批修复，新增断链不允许合入。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const rootArg = process.argv.find((a) => a.startsWith('--root='));
const root = rootArg ? path.resolve(rootArg.slice('--root='.length)) : path.resolve(scriptDir, '..');

const EXCLUDED_DIRS = new Set([
  '.git', '.idea', '.workbuddy', '.screenshots', 'node_modules', 'target',
  'platform-results', 'dist', 'h5-dist',
]);
const TEXT_EXTS = new Set(['.md', '.java', '.xml', '.json', '.ts', '.js', '.mjs', '.ps1', '.yml', '.yaml', '.properties']);

// 仓库根路径：<module>/docs/...、docs/... 或 archive/...；不允许前置 ../ 或 game-platform/（旧仓库根前缀）
const DOC_REF_RE = /(?:^|[\s(`"'])((?:[A-Za-z0-9._-]+\/)?(?:docs|archive)\/[A-Za-z0-9._/-]+\.(?:md|png|jpg|jpeg|svg))(?=[\s)`"'>,;:。；，、]|$)/g;
// 反斜杠形式的同等路径（docs\...、archive\...、<module>\docs\...），统一拒绝
const BACKSLASH_REF_RE = /(?:^|[\s(`"'])((?:[A-Za-z0-9._-]+\\)*(?:docs|archive)\\[A-Za-z0-9._\\/-]+\.(?:md|png|jpg|jpeg|svg))(?=[\s)`"'>,;:。；，、]|$)/g;

const MODULE_LOCAL_DOCS = new Set(['engine', 'mainserver', 'windowbench']);
const errors = [];
const addError = (msg) => errors.push(msg);

function readText(file) {
  try {
    return fs.readFileSync(file, 'utf8');
  } catch {
    return '';
  }
}

function walk(dir, out = []) {
  let entries;
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return out;
  }
  for (const entry of entries) {
    if (EXCLUDED_DIRS.has(entry.name)) continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walk(full, out);
    else if (entry.isFile() && TEXT_EXTS.has(path.extname(entry.name))) out.push(full);
  }
  return out;
}

function checkIndex(dirRel, indexRel) {
  const dirAbs = path.join(root, dirRel);
  const indexAbs = path.join(root, indexRel);
  let indexText;
  try {
    indexText = fs.readFileSync(indexAbs, 'utf8');
  } catch {
    addError(`索引缺失：${indexRel}`);
    return;
  }

  const mentioned = new Set();
  for (const m of indexText.matchAll(new RegExp(`${dirRel}/[A-Za-z0-9._-]+\\.md`, 'g'))) {
    mentioned.add(m[0]);
    if (!fs.existsSync(path.join(root, m[0]))) {
      addError(`${indexRel} 引用不存在的文档：${m[0]}`);
    }
  }

  if (fs.existsSync(dirAbs)) {
    for (const file of fs.readdirSync(dirAbs)) {
      if (!file.endsWith('.md')) continue;
      const rel = `${dirRel}/${file}`;
      if (!mentioned.has(rel)) addError(`${indexRel} 缺少登记行：${rel}`);
    }
  }
}

// 1. 索引覆盖
checkIndex('docs/plans/todo', 'docs/plans/plan-active.md');
checkIndex(['archive', 'plans', 'done'].join('/'), 'archive/plans/plan-done.md');

function checkModuleDocsIndex() {
  const dirRel = 'archive/module-docs';
  const indexRel = `${dirRel}/README.md`;
  const indexText = readText(path.join(root, indexRel));
  if (!indexText) {
    addError(`索引缺失：${indexRel}`);
    return;
  }
  for (const file of walk(path.join(root, dirRel))) {
    if (!file.endsWith('.md')) continue;
    const rel = path.relative(root, file).split(path.sep).join('/');
    if (rel === indexRel) continue;
    if (!indexText.includes(rel)) addError(`${indexRel} 缺少登记行：${rel}`);
  }
}
checkModuleDocsIndex();

// 2. 活动源码树中的仓库根文档引用
const files = walk(root);
for (const file of files) {
  const rel = path.relative(root, file).split(path.sep).join('/');
  if (rel === 'docs/rules.md' || rel === 'scripts/check-doc-links.mjs') continue; // 规则与脚本里的示例路径
  if (rel.startsWith('archive/history/')) continue; // 只读冻结的历史快照，不校验历史路径
  const text = readText(file);
  const topDir = rel.split('/')[0];
  const isModuleLocalDocs = MODULE_LOCAL_DOCS.has(topDir) && (rel.includes('/docs/') || rel.startsWith(`${topDir}/copilot-instructions.md`));

  for (const match of text.matchAll(BACKSLASH_REF_RE)) {
    addError(`反斜杠文档路径 ${rel} -> ${match[1]}（须改为 /）`);
  }

  for (const match of text.matchAll(DOC_REF_RE)) {
    const ref = match[1];
    // 模块内 copilot-instructions.md / docs/ 里的 `docs/01-...md` 是模块相对路径，规则允许
    if (isModuleLocalDocs && !ref.includes('/')) continue;
    // 模块内 `docs/07-frame-compression.md` 与代码注释：按仓库根检查，提醒改为 <module>/docs/...
    if (!fs.existsSync(path.join(root, ref))) {
      addError(`断链 ${rel} -> ${ref}`);
    }
  }
}

// 3. 入口与规则一致性
for (const entry of [
  'docs/README.md',
  'docs/current/README.md',
  'docs/plans/plan-active.md',
  'archive/plans/plan-done.md',
  'archive/module-docs/README.md',
  'archive/history/plan-status.md',
]) {
  const text = readText(path.join(root, entry));
  if (!text.includes('docs/rules.md')) addError(`${entry} 未指向 docs/rules.md`);
  if (text.includes('.trae/rules/plan-status-registration.md') &&
      !text.includes('已随 2026-12-18 文档重组删除')) {
    addError(`${entry} 仍引用已删除的规则文件 .trae/rules/plan-status-registration.md`);
  }
}

// 4. docs/current/ 默认阅读层体量守卫（规则见 docs/rules.md §6.4）
const CURRENT_DIR = path.join(root, 'docs', 'current');
let currentBytes = 0;
if (fs.existsSync(CURRENT_DIR)) {
  for (const file of fs.readdirSync(CURRENT_DIR)) {
    if (!file.endsWith('.md')) continue;
    const bytes = Buffer.byteLength(readText(path.join(CURRENT_DIR, file)));
    currentBytes += bytes;
    if (bytes > 12 * 1024) addError(`docs/current/ 单文件超过 12 KB：${file} (${bytes} bytes)`);
  }
  if (currentBytes > 40 * 1024) addError(`docs/current/ 总计超过 40 KB：${currentBytes} bytes`);
  for (const file of walk(CURRENT_DIR)) {
    const rel = path.relative(root, file).split(path.sep).join('/');
    if (readText(file).includes('archive/history/')) {
      addError(`${rel} 不得引用 archive/history/（现行层不依赖历史登记表）`);
    }
  }
}

// 兼容存根检查
if (fs.existsSync(path.join(root, 'docs/plans/plan-todo.md'))) {
  const stub = readText(path.join(root, 'docs/plans/plan-todo.md'));
  if (!stub.includes('docs/plans/plan-active.md')) {
    addError('docs/plans/plan-todo.md 存根未指向 docs/plans/plan-active.md');
  }
}

if (errors.length) {
  console.error(`check-doc-links: ${errors.length} 个错误`);
  for (const e of errors.slice(0, 120)) console.error(`  - ${e}`);
  if (errors.length > 120) console.error(`  ... 其余 ${errors.length - 120} 条略`);
  process.exitCode = 1;
} else {
  console.log('check-doc-links: 通过（索引覆盖、仓库根引用、规则入口均一致）');
}
