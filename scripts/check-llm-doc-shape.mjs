#!/usr/bin/env node
/**
 * LLM 适读形态守卫（新增/修改文档保持结构）。
 * 规则见 docs/rules.md §7；已含在 check-guards.mjs。
 *
 * 检查活动 Markdown（工作区 *.md，排除 archive/ 与仓库根人类文档）：
 *  1. 单份 <= 60 KB（61440 B）；超过必须按 §7 拆为「入口 + 同名子目录」；
 *  2. 单份 > 16 KB（16384 B）必须至少有 2 个 `#`–`####` 标题（标题 + 小节），
 *     或头部带导航/定位块（`> **定位` / `> **LLM` / `## 目录`）。
 * 只检查形态，不判断内容是否正确（内容评审与归档由 check-doc-layering 等负责）。
 *
 * 用法：node scripts/check-llm-doc-shape.mjs [--root=...]
 * 退出码：0 = 通过；1 = 存在超限或缺少结构的活动文档。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const rootArg = process.argv.find((a) => a.startsWith('--root='));
const root = rootArg ? path.resolve(rootArg.slice('--root='.length)) : path.resolve(scriptDir, '..');

const MAX_BYTES = 60 * 1024;
const STRUCTURE_MIN_BYTES = 16 * 1024;
const SKIP_DIRS = new Set(['.git', '.idea', '.workbuddy', '.screenshots', 'node_modules', 'target', 'dist', 'h5-dist', 'platform-results', 'archive']);

function activeMarkdown() {
  const out = [];
  const walk = (dir) => {
    let entries;
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const e of entries) {
      if (SKIP_DIRS.has(e.name)) continue;
      const full = path.join(dir, e.name);
      if (e.isDirectory()) walk(full);
      else if (e.isFile() && e.name.endsWith('.md')) out.push(path.relative(root, full).split(path.sep).join('/'));
    }
  };
  walk(root);
  return out;
}

const errors = [];
let checked = 0;
for (const rel of activeMarkdown()) {
  if (!rel.includes('/')) continue; // 仓库根 README / 许可证等人类文档豁免
  const abs = path.join(root, rel);
  if (!fs.existsSync(abs)) continue; // 工作区已删、索引未同步的文件不在此守卫范围
  checked++;
  const size = fs.statSync(abs).size;
  if (size > MAX_BYTES) {
    errors.push(`${rel}（${size} B > 60 KB）：按 docs/rules.md §7 拆为「入口 + 同名子目录」`);
    continue;
  }
  if (size <= STRUCTURE_MIN_BYTES) continue;
  const text = fs.readFileSync(abs, 'utf8');
  const headings = (text.match(/^#{1,4}\s/gm) || []).length;
  const hasNav = /^>\s*\*\*(定位|LLM)/m.test(text) || /^##\s*目录/m.test(text);
  if (headings < 2 && !hasNav) {
    errors.push(`${rel}（${size} B）：> 16 KB 必须有标题结构（# 标题 + 小节标题）或导航/定位块（docs/rules.md §7）`);
  }
}

if (errors.length > 0) {
  console.error(`check-llm-doc-shape: ${errors.length} 个错误`);
  for (const e of errors.slice(0, 40)) console.error(`  - ${e}`);
  process.exitCode = 1;
} else {
  console.log(`check-llm-doc-shape: 通过（${checked} 份活动文档均满足 LLM 适读形态：<= 60 KB，> 16 KB 有结构/导航）`);
}
