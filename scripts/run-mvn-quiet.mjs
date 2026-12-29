#!/usr/bin/env node
/**
 * Maven 低噪声执行封装（方案 1 + 方案 3 + 方案 4）。
 * 规则见 docs/current/verification.md §1、§5；用法：
 *   node scripts/run-mvn-quiet.mjs [maven-args...]
 *   node scripts/run-mvn-quiet.mjs --baseline=5180,26 test
 *
 * 行为：
 *  1. 全量 stdout/stderr 落盘 platform-results/mvn/<时间戳>-mvn.log，控制台只回显
 *     Surefire 聚合结果、失败/错误行、Reactor 汇总与最终 BUILD 状态；
 *  2. 按 target/surefire-reports/*.txt 生成「模块 / 运行 / 失败 / 错误 / 跳过」表；
 *  3. 全量 test 时与 5180 条 / 26 跳过基线对比，总数下降或新增跳过即报红；
 *  4. 退出码与 mvn 一致；失败时打印失败堆栈摘要与原始日志路径。
 *
 * 环境变量：
 *  - MVN_CMD：mvn 可执行文件（默认 Windows 用 mvn.cmd，其它平台用 mvn）
 *  - QUIET_JAVA_HOME：mvn 使用的 JDK（默认自动探测仓库验证要求的 JDK 25，可用
 *    空串显式沿用当前 JAVA_HOME）
 *  - QUIET_BASELINE：覆盖默认基线 `5180,26`（运行/跳过），设为空串可关闭基线守卫
 *  - QUIET_SHOW_LOG：设为 1 时额外回显原始日志（排障用）
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(scriptDir, '..');
const args = process.argv.slice(2);

function detectJdk25() {
  const roots = [
    process.env.USERPROFILE && path.join(process.env.USERPROFILE, '.jdks'),
    process.env.HOME && path.join(process.env.HOME, '.jdks'),
  ].filter(Boolean);
  for (const dir of roots) {
    let entries;
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { continue; }
    for (const e of entries) {
      if (!e.isDirectory() || !/^[\w.-]*25\.[\w.-]+$/.test(e.name)) continue;
      const candidate = path.join(dir, e.name);
      if (fs.existsSync(path.join(candidate, 'bin', 'java.exe')) ||
          fs.existsSync(path.join(candidate, 'bin', 'java'))) return candidate;
    }
  }
  return null;
}

const env = { ...process.env };
if (process.env.QUIET_JAVA_HOME === undefined) {
  const jdk25 = detectJdk25();
  if (jdk25) env.JAVA_HOME = jdk25;
} else if (process.env.QUIET_JAVA_HOME !== '') {
  env.JAVA_HOME = process.env.QUIET_JAVA_HOME;
}

const baselineArg = args.find((a) => a.startsWith('--baseline='));
const baselineValue = baselineArg
  ? baselineArg.slice('--baseline='.length)
  : (process.env.QUIET_BASELINE === undefined ? '5180,26' : process.env.QUIET_BASELINE);
const mavenArgs = baselineArg ? args.filter((a) => a !== baselineArg) : args;

const isFullTest = mavenArgs.length > 0 && mavenArgs.every((a) => !a.startsWith('-')) &&
  (mavenArgs.includes('test') || mavenArgs.includes('verify'));
const explicitBaseline = !!baselineArg || process.env.QUIET_BASELINE !== undefined;
const enforceBaseline = baselineValue.trim() !== '' && (isFullTest || explicitBaseline);
let baseline = null;
if (enforceBaseline) {
  const parts = baselineValue.split(',').map((n) => Number(n.trim()));
  if (parts.length !== 2 || parts.some((n) => !Number.isInteger(n) || n < 0)) {
    console.error(`run-mvn-quiet: 非法基线 "${baselineValue}"，期望 "运行数,跳过数"`);
    process.exit(2);
  }
  baseline = { run: parts[0], skipped: parts[1] };
}

const logDir = path.join(root, 'platform-results', 'mvn');
fs.mkdirSync(logDir, { recursive: true });
const stamp = new Date().toISOString().replace(/[:.]/g, '-');
const logFile = path.join(logDir, `${stamp}-mvn.log`);

// 让落盘日志包含每个执行块的 Results 汇总（根 POM 默认 printSummary=false 会连
// Results 块一起抑制，基线守卫依赖该行）；用户显式传 -Dsurefire.printSummary=false 时仍可覆盖。
const effectiveArgs = ['-B', '-Dsurefire.printSummary=true', ...mavenArgs];
const mvnCmd = process.env.MVN_CMD || (process.platform === 'win32' ? 'mvn.cmd' : 'mvn');
const child = spawnSync(mvnCmd, effectiveArgs, {
  cwd: root,
  env,
  stdio: ['ignore', 'pipe', 'pipe'],
  encoding: 'utf8',
  maxBuffer: 256 * 1024 * 1024,
  windowsHide: true,
  shell: process.platform === 'win32',
});

const stdout = child.stdout || '';
const stderr = child.stderr || '';
fs.writeFileSync(logFile, stdout + (stderr ? `\n--- STDERR ---\n${stderr}` : ''), 'utf8');
const allLines = (stdout + '\n' + stderr).split(/\r?\n/);

function line(e) { return String(e || '').replace(/\r$/, ''); }
function matchMavenResult(text) {
  const m = text.match(/Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)/);
  return m ? { run: +m[1], fail: +m[2], err: +m[3], skipped: +m[4] } : null;
}

// 1. Maven 自身输出的 Results 汇总（口径与 archive/reports/ 的 Results 表一致）
const mavenResults = [];
let currentModule = null;
const MODULE_HEADER = /^\[INFO\] -+< com\.zyd\.game:([A-Za-z0-9._-]+) >-+/;
for (const raw of allLines) {
  const s = line(raw);
  const header = s.match(MODULE_HEADER);
  if (header) currentModule = header[1];
  if (/^\[(INFO|ERROR)\]\s+Results:\s*$/.test(s)) {
    const next = allLines.slice(allLines.indexOf(raw) + 1, allLines.indexOf(raw) + 4)
      .map(line).find((l) => matchMavenResult(l));
    const r = matchMavenResult(next || '');
    if (r) mavenResults.push({ module: currentModule || '?', ...r });
  }
}

// 2. Surefire TXT 报告按本次执行的模块聚合（不把上次残留的 target 报告混进来）
const reportTotals = new Map(); // module -> {run, fail, err, skipped}
const failures = [];
const executedModules = new Set();
for (const raw of allLines) {
  const m = line(raw).match(/^\[INFO\] Building ([A-Za-z0-9._-]+) [\d.]+\s*$/);
  if (m) executedModules.add(m[1]);
}
// -pl 指定子模块时 working root 是子目录，Maven 只打印子模块名；用 -am 的 reactor 清单补齐
if (executedModules.size === 1 && mavenArgs.includes('-pl')) {
  const requested = mavenArgs[mavenArgs.indexOf('-pl') + 1];
  if (requested && !requested.includes(',') && !requested.startsWith('!')) {
    executedModules.add(path.basename(requested.replace(/^[^:]*:/, '')));
  }
}
const moduleDirs = new Set();
for (const m of executedModules) {
  const direct = path.join(root, m);
  if (fs.existsSync(path.join(direct, 'target', 'surefire-reports'))) {
    moduleDirs.add(direct);
  } else {
    for (const group of ['games', 'tools']) {
      const grouped = path.join(root, group, m, 'target', 'surefire-reports');
      if (fs.existsSync(grouped)) moduleDirs.add(path.join(root, group, m));
    }
  }
}
// -pl 子模块执行时，Maven 的 working root 就是该模块自身
if (executedModules.size === 1 && mavenArgs.includes('-pl')) {
  const req = mavenArgs[mavenArgs.indexOf('-pl') + 1];
  if (req && fs.existsSync(path.join(root, req, 'target', 'surefire-reports'))) {
    moduleDirs.add(path.join(root, req));
  }
}

function scanReports(dir) {
  let entries;
  try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return; }
  const module = path.relative(root, dir).split(path.sep).filter((p) => p !== 'target' && p !== 'surefire-reports').join('/');
  for (const entry of entries) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) { scanReports(full); continue; }
    if (!entry.name.endsWith('.txt')) continue;
    const text = fs.readFileSync(full, 'utf8');
    const summary = text.split(/\r?\n/).find((l) => l.startsWith('Tests run:'));
    const r = matchMavenResult(summary || '');
    if (!r) continue;
    const key = path.relative(root, full).split(path.sep).join('/');
    const acc = reportTotals.get(module) || { run: 0, fail: 0, err: 0, skipped: 0 };
    acc.run += r.run; acc.fail += r.fail; acc.err += r.err; acc.skipped += r.skipped;
    reportTotals.set(module, acc);
    if (r.fail + r.err > 0) {
      const lines = text.split(/\r?\n/).slice(3, 14).map((l) => `    ${l}`).join('\n');
      failures.push(`${key}\n${lines}`);
    }
  }
}
for (const dir of moduleDirs) {
  scanReports(path.join(dir, 'target', 'surefire-reports'));
}

const buildLine = allLines.find((l) => /^\[INFO\] BUILD (SUCCESS|FAILURE)/.test(l)) ||
  allLines.find((l) => /^\[ERROR\] BUILD FAILURE/.test(l)) || '(未找到 BUILD 状态)';
const errorLines = allLines.filter((l) => /^\[ERROR\]/.test(l) && !/^\[ERROR\] +/.test(l));
const summaryLines = allLines.filter((l) => /^\[(INFO|ERROR)\] Tests run: \d+, Failures:/.test(l) &&
  !l.includes(' -- in '));
const reactorLine = allLines.find((l) => /^\[INFO\] Reactor Summary:/.test(l));

console.log(`maven args: ${mavenArgs.join(' ') || '(none)'}`);
console.log(`log: ${path.relative(root, logFile).split(path.sep).join('/')}`);
console.log(buildLine.replace(/^\[(INFO|ERROR)\] /, ''));

const output = [];
if (summaryLines.length > 0) {
  output.push('Maven Results:');
  for (const l of summaryLines) output.push('  ' + l.replace(/^\[(INFO|ERROR)\] /, ''));
}
if (mavenResults.length > 0) {
  const total = mavenResults.reduce((a, r) => ({
    run: a.run + r.run, fail: a.fail + r.fail, err: a.err + r.err, skipped: a.skipped + r.skipped,
  }), { run: 0, fail: 0, err: 0, skipped: 0 });
  output.push(`Surefire Results: ${mavenResults.length} 个执行块 / ${total.run} 运行 / ${total.fail} 失败 / ${total.err} 错误 / ${total.skipped} 跳过`);
}
if (reportTotals.size > 0 && mavenArgs.includes('test') && !mavenArgs.includes('-DskipTests')) {
  output.push('Surefire 报告（按模块，来自 target/surefire-reports/*.txt）：');
  output.push('  模块 | 运行 | 失败 | 错误 | 跳过');
  for (const [module, r] of [...reportTotals.entries()].sort(([a], [b]) => a.localeCompare(b))) {
    output.push(`  ${module} | ${r.run} | ${r.fail} | ${r.err} | ${r.skipped}`);
  }
}
if (errorLines.length > 0) {
  output.push(`Maven ERROR（${errorLines.length} 行，前 30 行）：`);
  for (const l of errorLines.slice(0, 30)) output.push('  ' + l.replace(/^\[ERROR\] /, ''));
}
if (failures.length > 0) {
  output.push(`失败报告（${failures.length} 个类，前 20 个）：`);
  for (const f of failures.slice(0, 20)) output.push(f);
}
if (reactorLine && child.status !== 0) {
  const idx = allLines.indexOf(reactorLine);
  const tail = allLines.slice(idx, idx + 40)
    .filter((l) => /SUCCESS|FAILURE|SKIPPED/.test(l))
    .map((l) => '  ' + l.replace(/^\[INFO\] /, ''));
  output.push('Reactor Summary:');
  output.push(...tail);
}
if (process.env.QUIET_SHOW_LOG === '1') {
  output.push('原始日志：');
  output.push(...allLines);
}
console.log(output.join('\n'));

let exitCode = child.status === null ? 1 : child.status;
if (exitCode === 0 && baseline) {
  if (mavenResults.length === 0) {
    console.error('run-mvn-quiet: 基线守卫失败：未捕获到 Maven Results 汇总（测试是否被跳过？）');
    exitCode = 1;
  } else {
    const total = mavenResults.reduce((a, r) => ({
      run: a.run + r.run, fail: a.fail + r.fail, err: a.err + r.err, skipped: a.skipped + r.skipped,
    }), { run: 0, fail: 0, err: 0, skipped: 0 });
    if (total.run < baseline.run || total.skipped > baseline.skipped || total.fail > 0 || total.err > 0) {
      console.error(`run-mvn-quiet: 基线守卫失败：运行 ${total.run}（基线 >= ${baseline.run}）/ 跳过 ${total.skipped}（基线 <= ${baseline.skipped}）/ 失败 ${total.fail} / 错误 ${total.err}`);
      exitCode = 1;
    }
  }
}
process.exit(exitCode);
