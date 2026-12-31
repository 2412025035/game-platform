#!/usr/bin/env node
/**
 * Maven 低噪声执行封装。
 * 规则见 docs/current/verification.md §1；用法：
 *   node scripts/run-mvn-quiet.mjs [maven-args...]
 *   node scripts/run-mvn-quiet.mjs heavy [--] [ClassName ...]
 *   node scripts/run-mvn-quiet.mjs upgrade <module[,module...]> [--] [maven-args...]
 *   node scripts/run-mvn-quiet.mjs fast <module[,module...]> [--] [maven-args...]
 *   node scripts/run-mvn-quiet.mjs baseline-calibrate [-- <log-path>]
 *
 * 行为：
 *  0. heavy 子命令：跨平台运行三类重型验收（默认 127.0.0.1:6379，REDIS_HOST/REDIS_PORT 可覆盖），
 *     先用 TCP 探测 Redis，缺服务即失败；自动拼装 -Dtest=A,B,C 与 -Dtest.redis.host/port（PowerShell/bash 通用）；
 *  0a. upgrade 子命令：按依赖方向单向 -amd 重建目标模块及全部下游（只编译/安装，不跑测试），
 *      消除「改 actor-virtual 后只建 engine 仍跑旧 jar」的假成功；随命令打印受影响下游的 L1 定向提示；
 *  0b. fast 子命令：只对目标模块做定向 test（不 -am、不跑上游用例），须显式提供 -Dtest，
 *      避免把 L1 误用成 L2；运行前探测真 MySQL/Redis，缺服务即失败、不跳过；
 *  0c. baseline-calibrate [-- <log-path>] 子命令：从全量日志末尾的 Maven Total Results 与按类跳过摘要
 *      生成基线草稿并输出，不自动覆写基线文件；未传路径时只扫描包含「Maven Results:」的完整全量日志；
 *  1. 全量 stdout/stderr 流式写入 platform-results/mvn/<时间戳>-mvn.log（进程超时/被杀时也已有日志），
 *     控制台只回显 Surefire 汇总、失败列表、跳过白名单与最终 BUILD 状态；
 *  2. 按 target/surefire-reports/*.txt 生成「模块 / 运行 / 失败 / 错误 / 跳过」表，并汇总按类跳过情况；
 *  3. 全量 test/verify 时读取 scripts/verification-baseline.json：运行数不得低于基线、跳过数不得高于基线，
 *     且实际跳过必须与 skipAllowlist（测试类全限定名 → 期望跳过数 + 原因）逐类一致；
 *  4. 退出码与 mvn 一致；失败时打印全部失败类名、失败摘要与原始日志路径。
 *
 * 环境变量：
 *  - MVN_CMD：mvn 可执行文件（默认 Windows 用 mvn.cmd，其它平台用 mvn）
 *  - JAVA_HOME / QUIET_JAVA_HOME：mvn 使用的 JDK（默认自动探测 ~/.jdks 下的 JDK 25；
 *    QUIET_JAVA_HOME 可显式指定，设为空串沿用当前 JAVA_HOME）
 *  - QUIET_BASELINE_FILE：覆盖基线文件路径（默认 scripts/verification-baseline.json；设为空串关闭基线守卫）
 *  - QUIET_SHOW_LOG：设为 1 时额外回显原始日志（排障用）
 *  - QUIET_MYSQL_HOST / QUIET_MYSQL_PORT：L2/fast 前置真 MySQL TCP 探测（默认从 gm/gm-db.properties 解析）
 *  - QUIET_REDIS_HOST / QUIET_REDIS_PORT：L2/fast 前置真 Redis PING 探测（默认 127.0.0.1:6379 或 Maven -Dplatform.redis.endpoint）
 */
import fs from 'node:fs';
import path from 'node:path';
import net from 'node:net';
import { fileURLToPath } from 'node:url';
import { execFileSync, spawn } from 'node:child_process';

process.noDeprecation = true; // Windows 下 shell:true 传 args 的 DEP0190 提示，不改变行为

const HEAVY_CLASSES = [
  'ThreeGameServerMatchE2ETest',
  'CrossMatchLoadTest',
  'CrossServerNodeChaosTest',
];

/** 跨平台拼装重型验收命令，避免 PowerShell/bash 对 -Dtest=A\|B\|C 的引号分歧。 */
function heavyMavenArgs(argv) {
  const rest = argv[0] === '--' ? argv.slice(1) : argv;
  const classes = rest.length > 0 ? rest : HEAVY_CLASSES;
  const host = process.env.REDIS_HOST || '127.0.0.1';
  const port = Number(process.env.REDIS_PORT || 6379);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error(`REDIS_PORT 非法：${process.env.REDIS_PORT}`);
  }
  return {
    host,
    port,
    args: [
      '-pl', 'crossserver', '-am',
      '-Dsurefire.failIfNoSpecifiedTests=false',
      `-Dtest=${classes.join(',')}`,
      `-Dtest.redis.host=${host}`,
      `-Dtest.redis.port=${port}`,
      'test',
    ],
  };
}

function assertTcpReachable(host, port, label) {
  return new Promise((resolve) => {
    const socket = net.connect({ host, port });
    const done = (ok, reason) => { socket.destroy(); resolve({ ok, reason }); };
    socket.setTimeout(1500);
    socket.once('connect', () => done(true, ''));
    socket.once('timeout', () => done(false, '连接超时'));
    socket.once('error', (e) => done(false, e.message));
  });
}

function assertRedisPing(host, port) {
  return new Promise((resolve) => {
    const socket = net.connect({ host, port });
    let reply = '';
    let settled = false;
    const done = (ok, reason) => {
      if (settled) return;
      settled = true;
      socket.destroy();
      resolve({ ok, reason });
    };
    socket.setTimeout(1500);
    socket.once('connect', () => socket.write('PING\r\n'));
    socket.on('data', (chunk) => {
      reply += chunk.toString();
      if (reply.includes('PONG')) done(true, '');
      else if (reply.includes('-ERR') || reply.includes('-NOAUTH')) done(false, reply.trim());
    });
    socket.once('timeout', () => done(false, 'PING 超时'));
    socket.once('error', (e) => done(false, e.message));
    socket.once('close', () => { if (!settled) done(false, '连接提前关闭'); });
  });
}

/** 从根 POM 注入的 gm/gm-db.properties 解析真 MySQL 地址；环境变量可覆盖。 */
function resolveMysqlEndpoint(root, mavenArgs) {
  const host = process.env.QUIET_MYSQL_HOST;
  const port = process.env.QUIET_MYSQL_PORT;
  if (host || port) {
    return { host: host || '127.0.0.1', port: Number(port || 3306), source: 'QUIET_MYSQL_HOST/PORT' };
  }
  const arg = mavenArgs.find((a) => a.startsWith('-Dplatform.db.properties='));
  const propsPath = arg ? arg.slice('-Dplatform.db.properties='.length)
    : path.join(root, 'gm', 'gm-db.properties');
  try {
    const text = fs.readFileSync(propsPath, 'utf8');
    const m = text.match(/^\s*url\s*=\s*jdbc:mysql:\/\/([^/:]+)(?::(\d+))?/m);
    if (m) return { host: m[1], port: Number(m[2] || 3306), source: path.relative(root, propsPath) };
  } catch { /* 下方统一给出可操作错误 */ }
  return { host: null, port: null, source: propsPath };
}

/** 显式 -Dplatform.redis.endpoint 优先；否则默认资源库 redissource 的 session 节点通常在本机 6379。 */
function resolveRedisEndpoint(root, mavenArgs) {
  const hostEnv = process.env.QUIET_REDIS_HOST;
  const portEnv = process.env.QUIET_REDIS_PORT;
  if (hostEnv || portEnv) {
    return { host: hostEnv || '127.0.0.1', port: Number(portEnv || 6379), source: 'QUIET_REDIS_HOST/PORT' };
  }
  const arg = mavenArgs.find((a) => a.startsWith('-Dplatform.redis.endpoint='));
  if (arg) {
    const m = arg.slice('-Dplatform.redis.endpoint='.length).trim().match(/^([^:]+):(\d+)$/);
    if (m) return { host: m[1], port: Number(m[2]), source: '-Dplatform.redis.endpoint' };
  }
  return { host: '127.0.0.1', port: 6379, source: '默认本机 Redis（redissource.session 由测试侧读取资源库）' };
}

function validateEndpoint(kind, ep) {
  if (!ep.host || !Number.isInteger(ep.port) || ep.port < 1 || ep.port > 65535) {
    throw new Error(`${kind} 地址非法：${ep.host}:${ep.port}（来源 ${ep.source}）`);
  }
}

/** L2 与 fast 的前置真依赖探测：缺服务立即失败，绝不产生误导性跳过。 */
async function assertRealDependencies(root, mavenArgs) {
  const mysql = resolveMysqlEndpoint(root, mavenArgs);
  const redis = resolveRedisEndpoint(root, mavenArgs);
  validateEndpoint('MySQL', mysql);
  validateEndpoint('Redis', redis);
  const [db, cache] = await Promise.all([
    assertTcpReachable(mysql.host, mysql.port, 'MySQL'),
    assertRedisPing(redis.host, redis.port),
  ]);
  const failures = [];
  if (!db.ok) failures.push(`真 MySQL ${mysql.host}:${mysql.port} 不可达（${db.reason}；来源 ${mysql.source}；检查 gm/gm-db.properties 或 QUIET_MYSQL_HOST/PORT）`);
  if (!cache.ok) failures.push(`真 Redis ${redis.host}:${redis.port} PING 失败（${cache.reason}；来源 ${redis.source}；检查资源库 redissource 或 QUIET_REDIS_HOST/PORT）`);
  if (failures.length > 0) {
    console.error('run-mvn-quiet: 真依赖前置检查失败（fail-closed，不跳过）：');
    for (const f of failures) console.error('  - ' + f);
    return false;
  }
  console.log(`真依赖就绪：MySQL ${mysql.host}:${mysql.port} / Redis ${redis.host}:${redis.port}`);
  return true;
}

function upgradeMavenArgs(argv) {
  const [modules, ...rest] = argv[0] === '--' ? [null] : argv;
  if (!modules || modules.startsWith('-')) {
    throw new Error('upgrade 需要目标模块名：node scripts/run-mvn-quiet.mjs upgrade <module[,module...]>');
  }
  const list = modules.split(',').map((s) => s.trim()).filter(Boolean);
  if (list.length === 0) throw new Error('upgrade 模块列表为空');
  const extra = rest[0] === '--' ? rest.slice(1) : rest;
  return {
    modules: list,
    args: ['-pl', list.join(','), '-amd', '-Dmaven.test.skip=true', 'install', ...extra],
  };
}

function fastMavenArgs(argv) {
  const [modules, ...rest] = argv[0] === '--' ? [null] : argv;
  if (!modules || modules.startsWith('-')) {
    throw new Error('fast 需要目标模块名：node scripts/run-mvn-quiet.mjs fast <module[,module...]> -- -Dtest=<Class> [maven-args...]');
  }
  const list = modules.split(',').map((s) => s.trim()).filter(Boolean);
  if (list.length === 0) throw new Error('fast 模块列表为空');
  if (list.some((m) => m.includes(':'))) throw new Error('fast 只接受模块目录名（逗号分隔），不接受 :module 形式');
  const extra = rest[0] === '--' ? rest.slice(1) : rest;
  if (!extra.some((a) => a.startsWith('-Dtest='))) {
    throw new Error('fast 必须显式指定 -Dtest=<Class>（L1 定向验证禁止跑整模块全量）');
  }
  if (extra.includes('-am')) throw new Error('fast 禁止 -am（不得把上游依赖带进 test 阶段）');
  const needsDotD = ['-Dsurefire.failIfNoSpecifiedTests=false'];
  const args = ['-B', '-pl', list.join(','), ...needsDotD, ...extra, 'test'];
  if (args.includes('test') && args.filter((a) => a === 'test').length > 1) {
    args.pop(); // 调用方已显式写 test 时避免重复
  }
  return { modules: list, args };
}

/** 从指定（或最近一份完整全量）日志的 Maven Results + 按类跳过输出抽取基线草稿；不自动覆写文件。 */
function baselineCalibrate(root, argv) {
  const logDir = path.join(root, 'platform-results', 'mvn');
  let logs;
  const rest = argv[0] === '--' ? argv.slice(1) : argv;
  if (rest.length > 1) throw new Error('baseline-calibrate 最多接受一个日志路径');
  if (rest.length === 1) {
    const explicit = path.resolve(root, rest[0]);
    if (!fs.existsSync(explicit)) throw new Error(`日志不存在：${rest[0]}`);
    logs = [path.basename(explicit)];
  } else {
    try {
      logs = fs.readdirSync(logDir).filter((f) => f.endsWith('-mvn.log')).sort().reverse();
    } catch {
      throw new Error(`找不到日志目录 ${logDir}`);
    }
  }
  for (const logName of logs) {
    const text = fs.readFileSync(path.join(logDir, logName), 'utf8');
    const resultsBlock = text.split(/^Maven Results:\s*$/m).pop() || '';
    const summaryLines = [...resultsBlock.matchAll(/^\[(?:INFO|WARNING)\] Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)\s*$/gm)];
    const executionBlocks = (resultsBlock.match(/^Surefire Results: (\d+) 个执行块/m) || [])[1];
    if (summaryLines.length === 0 || !executionBlocks || Number(executionBlocks) < 10) continue;
    const mavenTotal = summaryLines.reduce((a, m) => ({
      run: a.run + Number(m[1]), fail: a.fail + Number(m[2]),
      err: a.err + Number(m[3]), skipped: a.skipped + Number(m[4]),
    }), { run: 0, fail: 0, err: 0, skipped: 0 });
    if (mavenTotal.fail > 0 || mavenTotal.err > 0) {
      throw new Error(`日志 ${logName} 存在失败/错误，不能用于校准基线`);
    }
    const skipBlock = text.split(/^跳过（\d+ 条，按类）：\s*$/m).pop();
    const skipLines = [...(skipBlock || '').matchAll(/^  ([A-Za-z0-9_.$]+) \| (\d+) 条 \| (.+)$/gm)];
    const run = mavenTotal.run;
    const skipped = mavenTotal.skipped;
    const skipAllowlist = {};
    for (const m of skipLines) skipAllowlist[m[1]] = { skipped: Number(m[2]), reason: m[3] };
    const skipTotal = Object.values(skipAllowlist).reduce((a, r) => a + r.skipped, 0);
    if (skipTotal !== skipped) {
      // 历史日志若没有 runner 按类跳过摘要，则用当前基线的逐类原因补齐（总数仍须逐类一致）。
      const current = JSON.parse(fs.readFileSync(path.join(root, 'scripts', 'verification-baseline.json'), 'utf8'));
      const filled = {};
      for (const [cls, info] of Object.entries(current.skipAllowlist)) {
        if (!skipAllowlist[cls]) filled[cls] = info;
      }
      const filledTotal = Object.values(filled).reduce((a, r) => a + r.skipped, 0);
      if (skipTotal + filledTotal === skipped) Object.assign(skipAllowlist, filled);
    }
    const finalSkipTotal = Object.values(skipAllowlist).reduce((a, r) => a + r.skipped, 0);
    const current = JSON.parse(fs.readFileSync(path.join(root, 'scripts', 'verification-baseline.json'), 'utf8'));
    console.log(`基线草稿来源：platform-results/mvn/${logName}`);
    console.log(`全量结果：${run} 运行 / ${skipped} 跳过；按类跳过 ${finalSkipTotal} 条 / ${Object.keys(skipAllowlist).length} 类`);
    console.log(`当前基线：${current.run} 运行 / ${current.skipped} 跳过；按类跳过 ${Object.keys(current.skipAllowlist).length} 类`);
    if (finalSkipTotal !== skipped) {
      console.error(`run-mvn-quiet: 按类跳过合计 ${finalSkipTotal} 与总跳过 ${skipped} 不一致，需先核对日志再校准`);
      return 1;
    }
    console.log('以下为草稿（不自动覆写 scripts/verification-baseline.json；须核对每条跳过原因并写入 comment 后由人工更新）：');
    console.log(JSON.stringify({ run, skipped, skipAllowlist }, null, 2));
    return 0;
  }
  throw new Error('最近的全量日志中未捕获到完整全量 Maven Results（需 ≥ 10 个执行块）；请先跑一次全量 node scripts/run-mvn-quiet.mjs test');
}

async function main() {
  const scriptDir = path.dirname(fileURLToPath(import.meta.url));
  const root = path.resolve(scriptDir, '..');
  let heavy = null;
  let upgrade = null;
  let fast = null;
  let userArgs = process.argv.slice(2);
  if (userArgs[0] === 'baseline-calibrate') {
    try { return baselineCalibrate(root, userArgs.slice(1)); } catch (e) { console.error(`run-mvn-quiet: ${e.message}`); return 2; }
  }
  if (userArgs[0] === 'upgrade') {
    try { upgrade = upgradeMavenArgs(userArgs.slice(1)); } catch (e) { console.error(`run-mvn-quiet: ${e.message}`); return 2; }
    userArgs = upgrade.args;
  } else if (userArgs[0] === 'fast') {
    try { fast = fastMavenArgs(userArgs.slice(1)); } catch (e) { console.error(`run-mvn-quiet: ${e.message}`); return 2; }
    userArgs = fast.args;
  } else if (userArgs[0] === 'heavy') {
    try {
      heavy = heavyMavenArgs(userArgs.slice(1));
    } catch (e) {
      console.error(`run-mvn-quiet: ${e.message}`);
      return 2;
    }
    const redis = await assertRedisPing(heavy.host, heavy.port);
    if (!redis.ok) {
      console.error(`run-mvn-quiet: 重型验收需要真 Redis ${heavy.host}:${heavy.port}（${redis.reason || '不可达'}）；可用 REDIS_HOST / REDIS_PORT 覆盖，缺服务即失败、不跳过`);
      return 1;
    }
    userArgs = heavy.args;
  }
  const mavenArgs = normalizeMavenArgs(userArgs);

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

  // 全量回归与 fast 定向验证前先探测本机真 MySQL/Redis，缺服务立即失败（fail-closed，不产生跳过）。
  if ((isFullTest || fast) && !await assertRealDependencies(root, mavenArgs)) return 1;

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
  if (upgrade) {
    console.log(`upgrade: 已按 -amd 单向重建 ${upgrade.modules.join(',')} 及其全部下游（只 install，不跑测试）；`
      + '接下来按 docs/current/verification.md §1 对受影响上层执行 fast/L1 定向验证');
  }
  if (fast) {
    console.log(`fast: 仅测 ${fast.modules.join(',')}（不 -am、不跑上游用例）`);
  }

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
  // 基线校准需要从全量日志复原「按类跳过」：优先读本次 runner 控制台摘要，否则从
  // target/surefire-reports/*.txt 与当前基线补齐（见 baselineCalibrate）。
  if (skipByClass.size > 0) {
    const allow = baseline?.skipAllowlist || {};
    const totalSkipped = [...skipByClass.values()].reduce((a, r) => a + r.skipped, 0);
    output.push(`跳过（${totalSkipped} 条，按类）：`);
    fs.appendFileSync(logFile, `\n跳过（${totalSkipped} 条，按类）：\n`);
    for (const [cls, info] of [...skipByClass.entries()].sort(([a], [b]) => a.localeCompare(b))) {
      const reason = allow[cls]?.reason;
      const lineText = `  ${cls} | ${info.skipped} 条 | ${reason || '未登记'}`;
      output.push(lineText);
      fs.appendFileSync(logFile, lineText + '\n');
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
