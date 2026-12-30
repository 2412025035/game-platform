#!/usr/bin/env node
/**
 * Maven 低噪声执行封装。
 * 规则见 docs/current/verification.md §1；用法：
 *   node scripts/run-mvn-quiet.mjs [maven-args...]
 *
 * 行为：
 *  1. 全量 stdout/stderr 流式写入 platform-results/mvn/<时间戳>-mvn.log（进程超时/被杀时也已有日志），
 *     控制台只回显 Surefire 汇总、失败列表、跳过白名单与最终 BUILD 状态；
 *  2. 按 target/surefire-reports/*.txt 生成「模块 / 运行 / 失败 / 错误 / 跳过」表，并汇总按类跳过情况；
 *  3. 全量 test/verify 时读取 scripts/verification-baseline.json：运行数不得低于基线、跳过数不得高于基线，
 *     且实际跳过必须与 skipAllowlist（测试类全限定名 → 期望跳过数 + 原因）逐类一致；
 *  4. 退出码与 mvn 一致；失败时打印全部失败类名、失败摘要与原始日志路径。
 *
 * 环境变量：
 *  - MVN_CMD：mvn 可执行文件（默认 Windows 用 mvn.cmd，其它平台用 mvn）
 *  - QUIET_JAVA_HOME：mvn 使用的 JDK（默认自动探测 ~/.jdks 下的 JDK 25，可用空串显式沿用当前 JAVA_HOME）
 *  - QUIET_BASELINE_FILE：覆盖基线文件路径（默认 scripts/verification-baseline.json；设为空串关闭基线守卫）
 *  - QUIET_SHOW_LOG：设为 1 时额外回显原始日志（排障用）
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync, spawn } from 'node:child_process';

process.noDeprecation = true; // Windows 下 shell:true 传 args 的 DEP0190 提示，不改变行为

async function main() {
  const scriptDir = path.dirname(fileURLToPath(import.meta.url));
  const root = path.resolve(scriptDir, '..');
  const mavenArgs = normalizeMavenArgs(process.argv.slice(2));

  /**
   * Windows PowerShell 5.1 会把带点号的 `-Dsurefire.failIfNoSpecifiedTests=false`
   * 拆成 `['-Dsurefire', '.failIfNoSpecifiedTests=false']`（`-Dtest.redis.host=...` 同理）。
   * 只把紧随其后、以 `.` 或 `=` 开头的片段拼回前一个 `-D` 参数，不改变其它参数。
   */
  function normalizeMavenArgs(args) {
    const out = [];
    for (const arg of args) {
      const prev = out[out.length - 1];
      if (prev && prev.startsWith('-D') && !prev.includes('=') && /^[.=]/.test(arg)) {
        out[out.length - 1] = prev + arg;
      } else {
        out.push(arg);
      }
    }
    return out;
  }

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

  const isFullTest = mavenArgs.length > 0 && mavenArgs.every((a) => !a.startsWith('-')) &&
    (mavenArgs.includes('test') || mavenArgs.includes('verify'));

  const baselineFile = process.env.QUIET_BASELINE_FILE === undefined
    ? path.join(scriptDir, 'verification-baseline.json')
    : (process.env.QUIET_BASELINE_FILE === '' ? null : path.resolve(root, process.env.QUIET_BASELINE_FILE));

  function loadBaseline() {
    let parsed;
    try {
      parsed = JSON.parse(fs.readFileSync(baselineFile, 'utf8'));
    } catch (e) {
      throw new Error(`无法读取基线文件 ${path.relative(root, baselineFile)}：${e.message}`);
    }
    if (!Number.isInteger(parsed.run) || parsed.run < 0 ||
        !Number.isInteger(parsed.skipped) || parsed.skipped < 0) {
      throw new Error('基线文件须包含非负整数 run 与 skipped');
    }
    if (!parsed.skipAllowlist || typeof parsed.skipAllowlist !== 'object' || Array.isArray(parsed.skipAllowlist)) {
      throw new Error('基线文件须包含 skipAllowlist 对象（测试类全限定名 → { skipped, reason }）');
    }
    for (const [cls, entry] of Object.entries(parsed.skipAllowlist)) {
      if (!entry || !Number.isInteger(entry.skipped) || entry.skipped <= 0 ||
          typeof entry.reason !== 'string' || entry.reason.trim() === '') {
        throw new Error(`skipAllowlist["${cls}"] 须包含正整数 skipped 与非空 reason`);
      }
    }
    return parsed;
  }

  let baseline = null;
  if (baselineFile && fs.existsSync(baselineFile)) {
    try {
      baseline = loadBaseline();
    } catch (e) {
      console.error(`run-mvn-quiet: 基线配置错误：${e.message}`);
      return 2;
    }
  } else if (isFullTest && baselineFile) {
    console.error(`run-mvn-quiet: 缺少基线文件 ${path.relative(root, baselineFile)}（全量回归必须带基线守卫）`);
    return 2;
  }

  // 全量回归前先跑快速守卫（文档双校验、基线结构、重型用例排除与 0 Assume），失败即中止，不碰旧报告。
  if (isFullTest) {
    try {
      const guardOut = execFileSync(process.execPath, [path.join(scriptDir, 'check-guards.mjs')], {
        cwd: root, encoding: 'utf8',
      }).trim();
      if (guardOut) console.log(guardOut);
    } catch (e) {
      const detail = `${e.stdout || ''}${e.stderr || ''}`.trim() || e.message;
      console.error(`run-mvn-quiet: 快速守卫失败，已中止全量回归：\n${detail}`);
      return 1;
    }
  }

  // 运行前清掉旧 Surefire 报告，避免未被本次执行触及的类（含默认排除的重型用例）残留报告混入汇总。
  function cleanSurefireReports(dir) {
    let entries;
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const entry of entries) {
      if (!entry.isDirectory()) continue;
      if (['.git', '.idea', '.workbuddy', '.screenshots', 'node_modules', 'platform-results', 'dist', 'h5-dist'].includes(entry.name)) continue;
      const full = path.join(dir, entry.name);
      if (entry.name === 'surefire-reports') {
        fs.rmSync(full, { recursive: true, force: true });
        continue;
      }
      cleanSurefireReports(full);
    }
  }
  if ((mavenArgs.includes('test') || mavenArgs.includes('verify')) &&
      !mavenArgs.includes('-DskipTests') && !mavenArgs.includes('-Dmaven.test.skip=true')) {
    cleanSurefireReports(root);
  }

  const logDir = path.join(root, 'platform-results', 'mvn');
  fs.mkdirSync(logDir, { recursive: true });
  const stamp = new Date().toISOString().replace(/[:.]/g, '-');
  const logFile = path.join(logDir, `${stamp}-mvn.log`);

  // 让落盘日志包含每个执行块的 Results 汇总（根 POM 默认 printSummary=false 会连
  // Results 块一起抑制，基线守卫依赖该行）；用户显式传 -Dsurefire.printSummary=false 时仍可覆盖。
  const effectiveArgs = ['-B', '-Dsurefire.printSummary=true', ...mavenArgs];
  const mvnCmd = process.env.MVN_CMD || (process.platform === 'win32' ? 'mvn.cmd' : 'mvn');

  console.log(`maven args: ${mavenArgs.join(' ') || '(none)'}`);
  console.log(`log: ${path.relative(root, logFile).split(path.sep).join('/')}`);

  function runMaven() {
    return new Promise((resolve) => {
      let stdout = '';
      let stderr = '';
      let spawnError = null;
      let settled = false;
      const log = fs.createWriteStream(logFile, { flags: 'w' });
      const finish = (status) => {
        if (settled) return;
        settled = true;
        log.end(() => resolve({ status, stdout, stderr, spawnError }));
      };
      const child = spawn(mvnCmd, effectiveArgs, {
        cwd: root,
        env,
        stdio: ['ignore', 'pipe', 'pipe'],
        windowsHide: true,
        shell: process.platform === 'win32',
      });
      const collect = (stream, isStderr) => {
        stream.setEncoding('utf8');
        stream.on('data', (chunk) => {
          log.write(chunk);
          if (isStderr) stderr += chunk; else stdout += chunk;
        });
      };
      collect(child.stdout, false);
      collect(child.stderr, true);
      child.on('error', (err) => {
        spawnError = err;
        finish(1);
      });
      child.on('close', (code) => finish(code === null ? 1 : code));
    });
  }

  const { status, stdout, stderr, spawnError } = await runMaven();
  const allLines = (stdout + (stderr ? `\n${stderr}` : '')).split(/\r?\n/);

  function line(e) { return String(e || '').replace(/\r$/, ''); }
  function matchMavenResult(text) {
    const m = text.match(/Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)/);
    return m ? { run: +m[1], fail: +m[2], err: +m[3], skipped: +m[4] } : null;
  }

  // 1. Maven 自身输出的 Results 汇总（口径与 archive/reports/ 的 Results 表一致）；
  //    直接按行扫描「非 per-class 的 Tests run 汇总行」，避免失败时 Results 块被失败明细拉长而漏配。
  const mavenResults = [];
  let currentModule = null;
  const MODULE_HEADER = /^\[INFO\] -+< com\.zyd\.game:([A-Za-z0-9._-]+) >-+/;
  for (const raw of allLines) {
    const s = line(raw);
    const header = s.match(MODULE_HEADER);
    if (header) currentModule = header[1];
    if (/^\[(INFO|WARNING|ERROR)\] Tests run: \d+, Failures:/.test(s) && !s.includes(' -- in ')) {
      const r = matchMavenResult(s);
      if (r) mavenResults.push({ module: currentModule || '?', ...r });
    }
  }

  // 2. Surefire TXT 报告按本次执行的模块聚合（不把上次残留的 target 报告混进来）
  const reportTotals = new Map(); // module -> {run, fail, err, skipped}
  const failureNames = [];
  const failures = [];
  const skipByClass = new Map(); // FQCN -> { skipped, module }
  const moduleDirs = new Set();
  for (const m of new Set(mavenResults.map((r) => r.module))) {
    if (m === '?') continue;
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
  if (mavenArgs.includes('-pl')) {
    const req = mavenArgs[mavenArgs.indexOf('-pl') + 1];
    if (req && !req.includes(',') && !req.startsWith('!') &&
        fs.existsSync(path.join(root, req, 'target', 'surefire-reports'))) {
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
      if (r.skipped > 0) {
        const fqcn = (summary.match(/-- in ([A-Za-z0-9_.$]+)/) || [])[1]
          || path.basename(entry.name, '.txt');
        const prev = skipByClass.get(fqcn);
        skipByClass.set(fqcn, { skipped: (prev?.skipped || 0) + r.skipped, module });
      }
      if (r.fail + r.err > 0) {
        failureNames.push(key);
        const detail = text.split(/\r?\n/).slice(3, 14).map((l) => `    ${l}`).join('\n');
        failures.push({ key, detail });
      }
    }
  }
  for (const dir of moduleDirs) {
    scanReports(path.join(dir, 'target', 'surefire-reports'));
  }

  const buildLine = allLines.find((l) => /^\[INFO\] BUILD (SUCCESS|FAILURE)/.test(l)) ||
    allLines.find((l) => /^\[ERROR\] BUILD FAILURE/.test(l)) || '(未找到 BUILD 状态)';
  const errorLines = allLines.filter((l) => /^\[ERROR\]/.test(l) && l.replace(/^\[ERROR\]\s*/, '') !== '');
  const summaryLines = allLines.filter((l) => /^\[(INFO|WARNING|ERROR)\] Tests run: \d+, Failures:/.test(l) &&
    !l.includes(' -- in '));
  const reactorLine = allLines.find((l) => /^\[INFO\] Reactor Summary[: ]/.test(l));
  const slowest = [];
  for (const raw of allLines) {
    const m = line(raw).match(
      /^\[(?:INFO|WARNING|ERROR)\] Tests run: .*Time elapsed: ([0-9.]+) s .*?-- in ([A-Za-z0-9_.$]+)/);
    if (m) slowest.push({ elapsed: +m[1], cls: m[2] });
  }
  slowest.sort((a, b) => b.elapsed - a.elapsed);

  console.log(buildLine.replace(/^\[(INFO|ERROR)\] /, ''));

  const output = [];
  if (summaryLines.length > 0) {
    output.push('Maven Results:');
    for (const l of summaryLines) output.push('  ' + l.replace(/^\[(INFO|WARNING|ERROR)\] /, ''));
  }
  let mavenTotal = null;
  if (mavenResults.length > 0) {
    mavenTotal = mavenResults.reduce((a, r) => ({
      run: a.run + r.run, fail: a.fail + r.fail, err: a.err + r.err, skipped: a.skipped + r.skipped,
    }), { run: 0, fail: 0, err: 0, skipped: 0 });
    output.push(`Surefire Results: ${mavenResults.length} 个执行块 / ${mavenTotal.run} 运行 / ${mavenTotal.fail} 失败 / ${mavenTotal.err} 错误 / ${mavenTotal.skipped} 跳过`);
  }
  if (reportTotals.size > 0 && mavenArgs.includes('test') && !mavenArgs.includes('-DskipTests')) {
    output.push('Surefire 报告（按模块，来自 target/surefire-reports/*.txt）：');
    output.push('  模块 | 运行 | 失败 | 错误 | 跳过');
    for (const [module, r] of [...reportTotals.entries()].sort(([a], [b]) => a.localeCompare(b))) {
      output.push(`  ${module} | ${r.run} | ${r.fail} | ${r.err} | ${r.skipped}`);
    }
  }
  if (skipByClass.size > 0) {
    const allow = baseline?.skipAllowlist || {};
    const totalSkipped = [...skipByClass.values()].reduce((a, r) => a + r.skipped, 0);
    output.push(`跳过（${totalSkipped} 条，按类）：`);
    for (const [cls, info] of [...skipByClass.entries()].sort(([a], [b]) => a.localeCompare(b))) {
      const reason = allow[cls]?.reason;
      output.push(`  ${cls} | ${info.skipped} 条 | ${reason || '未登记'}`);
    }
  }
  if (slowest.length > 0) {
    output.push('最慢测试类（前 10，单类耗时）：');
    for (const s of slowest.slice(0, 10)) output.push(`  ${s.elapsed.toFixed(2)} s  ${s.cls}`);
  }
  if (errorLines.length > 0) {
    output.push(`Maven ERROR（${errorLines.length} 行，前 30 行）：`);
    for (const l of errorLines.slice(0, 30)) output.push('  ' + l.replace(/^\[ERROR\] /, ''));
  }
  if (failureNames.length > 0) {
    output.push(`失败类（${failureNames.length} 个）：`);
    for (const key of failureNames) output.push(`  ${key}`);
    output.push(`失败报告摘要（前 ${Math.min(20, failures.length)} 个）：`);
    for (const f of failures.slice(0, 20)) output.push(`  ${f.key}\n${f.detail}`);
  }
  if (reactorLine && status !== 0) {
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

  let exitCode = status;
  const baselineErrors = [];
  if (spawnError) {
    baselineErrors.push(`无法启动 Maven：${spawnError.message}`);
    exitCode = 1;
  }
  if (exitCode === 0 && isFullTest && baseline) {
    if (!mavenTotal) {
      baselineErrors.push('未捕获到 Maven Results 汇总（测试是否被跳过？）');
    } else {
      if (mavenTotal.run < baseline.run || mavenTotal.skipped > baseline.skipped ||
          mavenTotal.fail > 0 || mavenTotal.err > 0) {
        baselineErrors.push(`运行 ${mavenTotal.run}（基线 ≥ ${baseline.run}）/ 跳过 ${mavenTotal.skipped}（基线 ≤ ${baseline.skipped}）/ 失败 ${mavenTotal.fail} / 错误 ${mavenTotal.err}`);
      }
      const allow = baseline.skipAllowlist || {};
      const seen = new Set();
      for (const [cls, info] of skipByClass) {
        seen.add(cls);
        const a = allow[cls];
        if (!a) {
          baselineErrors.push(`未登记的跳过类 ${cls}（${info.skipped} 条）`);
        } else if (a.skipped !== info.skipped) {
          baselineErrors.push(`跳过数变化 ${cls}：实际 ${info.skipped} / 登记 ${a.skipped}（${a.reason}）`);
        }
      }
      for (const [cls, a] of Object.entries(allow)) {
        if (!seen.has(cls)) {
          baselineErrors.push(`白名单类未产生跳过或未运行：${cls}（登记 ${a.skipped} 条：${a.reason}）`);
        }
      }
    }
  }
  if (baselineErrors.length > 0) {
    console.error('run-mvn-quiet: 基线校验失败：');
    for (const e of baselineErrors) console.error('  - ' + e);
    if (exitCode === 0) exitCode = 1;
  } else if (exitCode === 0 && isFullTest && baseline) {
    console.log(`baseline: 通过（运行 ${mavenTotal.run} / 跳过 ${mavenTotal.skipped}，跳过类全部在白名单）`);
  }
  return exitCode;
}

main().then((code) => {
  process.exitCode = code;
}).catch((e) => {
  console.error(e && e.stack ? e.stack : String(e));
  process.exitCode = 1;
});
