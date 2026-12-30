#!/usr/bin/env node
/**
 * 快速守卫入口（不跑 Maven 测试，适合提交前/文档与守卫变更后执行）。
 * 规则见 docs/current/verification.md §1；用法：
 *   node scripts/check-guards.mjs
 *
 * 校验内容：
 *  1. 运行 check-doc-links.mjs、check-doc-layering.mjs、check-db-doc-coverage.mjs（db/schema 表覆盖）与 check-llm-doc-shape.mjs（活动文档 LLM 适读形态）；
 *  2. scripts/verification-baseline.json 结构与 skipAllowlist 类存在性；
 *  3. 根 POM 默认排除三类重型验收用例，且三类源码不含 Assume；
 *  4. docs/current/ 的全量验收计数与基线一致，不出现与基线冲突的硬编码数字。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(scriptDir, '..');
const failures = [];
const fail = (msg) => failures.push(msg);

function runNode(script, label) {
  try {
    const out = execFileSync(process.execPath, [path.join(scriptDir, script)], {
      cwd: root, encoding: 'utf8',
    }).trim();
    if (out) console.log(out);
  } catch (e) {
    const detail = `${e.stdout || ''}${e.stderr || ''}`.trim() || e.message;
    fail(`${label} 失败：${detail}`);
  }
}

runNode('check-doc-links.mjs', '文档索引与路径');
runNode('check-doc-layering.mjs', '文档分层与归档隔离');
runNode('check-db-doc-coverage.mjs', '数据库文档表覆盖');
runNode('check-llm-doc-shape.mjs', 'LLM 文档形态');

const baselinePath = path.join(scriptDir, 'verification-baseline.json');
let baseline = null;
try {
  baseline = JSON.parse(fs.readFileSync(baselinePath, 'utf8'));
} catch (e) {
  fail(`无法读取基线文件 ${path.relative(root, baselinePath)}：${e.message}`);
}
if (baseline) {
  if (!Number.isInteger(baseline.run) || baseline.run < 0 ||
      !Number.isInteger(baseline.skipped) || baseline.skipped < 0) {
    fail('基线文件须包含非负整数 run 与 skipped');
  }
  if (!baseline.skipAllowlist || typeof baseline.skipAllowlist !== 'object' ||
      Array.isArray(baseline.skipAllowlist)) {
    fail('基线文件须包含 skipAllowlist 对象');
  } else {
    for (const [cls, entry] of Object.entries(baseline.skipAllowlist)) {
      if (!entry || !Number.isInteger(entry.skipped) || entry.skipped <= 0 ||
          typeof entry.reason !== 'string' || entry.reason.trim() === '') {
        fail(`skipAllowlist["${cls}"] 须包含正整数 skipped 与非空 reason`);
      }
    }
  }
  // 现行层只引用基线值；旧口径须显式标注「旧口径/历史口径」并指向证据报告，避免与当前基线冲突。
  const allowed = new Set([String(baseline.run), String(baseline.skipped)]);
  const currentDir = path.join(root, 'docs', 'current');
  for (const name of fs.readdirSync(currentDir)) {
    if (!name.endsWith('.md')) continue;
    const rel = `docs/current/${name}`;
    const lines = fs.readFileSync(path.join(currentDir, name), 'utf8').split(/\r?\n/);
    lines.forEach((text, idx) => {
      if (!/全量|\b\d{4,}\s*\/\s*\d+\s*\/\s*\d+\s*\/\s*\d+\b/.test(text)) return;
      for (const m of text.matchAll(/(?<!\d)(\d{4,})\s*\/\s*(\d+)\s*\/\s*(\d+)\s*\/\s*(\d+)(?!\d)/g)) {
        const [full, run, failCount, errCount, skipped] = m;
        if (run === String(baseline.run) && failCount === '0' && errCount === '0' && skipped === String(baseline.skipped)) continue;
        const isHistorical = /(?:旧口径|历史口径|该报告为|当时全量)/.test(text) &&
          /archive\/reports\/|archive\/plans\/done\//.test(text);
        if (!isHistorical) {
          fail(`${rel}:${idx + 1} 全量计数 ${full} 与基线 ${baseline.run}/0/0/${baseline.skipped} 不一致（旧口径须标注并指向 archive/ 证据）`);
        }
      }
    });
  }
}

const HEAVY = {
  CrossMatchLoadTest: 'crossserver/src/test/java/com/zyd/game/crossserver/match/CrossMatchLoadTest.java',
  CrossServerNodeChaosTest: 'crossserver/src/test/java/com/zyd/game/crossserver/CrossServerNodeChaosTest.java',
  ThreeGameServerMatchE2ETest: 'crossserver/src/test/java/com/zyd/game/crossserver/ThreeGameServerMatchE2ETest.java',
};
const pomText = fs.readFileSync(path.join(root, 'pom.xml'), 'utf8');
for (const [cls, rel] of Object.entries(HEAVY)) {
  if (!pomText.includes(`**/${cls}.java`)) {
    fail(`根 POM Surefire excludes 缺少重型验收类：**/${cls}.java`);
  }
  const abs = path.join(root, rel);
  if (!fs.existsSync(abs)) {
    fail(`重型验收源码不存在：${rel}`);
    continue;
  }
  const text = fs.readFileSync(abs, 'utf8');
  if (/org\.junit\.Assume(?:s)?\b|Assume\.assume|Assumptions\.assume/.test(text)) {
    fail(`重型验收用例不得使用 Assume（缺参数即失败）：${rel}`);
  }
}

if (baseline?.skipAllowlist && typeof baseline.skipAllowlist === 'object') {
  const testFiles = new Map();
  const skipDirs = new Set(['.git', '.idea', '.workbuddy', '.screenshots', 'node_modules', 'target', 'dist', 'h5-dist', 'platform-results']);
  const walk = (dir) => {
    let entries;
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const e of entries) {
      if (skipDirs.has(e.name)) continue;
      const full = path.join(dir, e.name);
      if (e.isDirectory()) walk(full);
      else if (e.isFile() && e.name.endsWith('.java') && full.includes(`${path.sep}src${path.sep}test${path.sep}java${path.sep}`)) {
        const rel = path.relative(root, full).split(path.sep).join('/');
        testFiles.set(rel, true);
      }
    }
  };
  walk(root);
  for (const cls of Object.keys(baseline.skipAllowlist)) {
    const suffix = cls.replace(/\./g, '/') + '.java';
    const exists = [...testFiles.keys()].some((rel) => rel.endsWith(suffix));
    if (!exists) fail(`skipAllowlist 指向的测试类源码不存在：${cls}`);
  }
}

if (failures.length > 0) {
  console.error('check-guards: 失败');
  for (const f of failures) console.error('  - ' + f);
  process.exitCode = 1;
} else {
  console.log('check-guards: 通过（文档双校验、数据库表覆盖、LLM 文档形态、基线结构与跳过白名单、重型用例排除与 0 Assume 均一致）');
}
