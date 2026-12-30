#!/usr/bin/env node
/**
 * 生成 / 刷新 S3 字段号基线 `proto/baseline/field-numbers.txt`。
 *
 * 规则：`proto/README.md` 的字段冻结约定 + `archive/plans/done/s3-protocol-evolution-gate-design-2026-12-25.md`。
 * **刷新基线只在阶段三经审批后执行**：先确认旧发送端清零与全量上线证据，再跑本脚本并把 diff 纳入评审。
 * 只追加新字段不需要刷新基线（基线校验对新增字段一律放行）。
 *
 * 用法：`node scripts/gen-proto-baseline.mjs [--skip-build]`
 * 实际由 `tools/proto-gen` 启动脚本调 `ProtoGenMain --emit-baseline`，与 `--check` 共用同一份字段采集逻辑。
 */
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(scriptDir, '..');
const ps1 = path.join(root, 'tools', 'proto-gen', 'proto-gen.ps1');

if (process.platform !== 'win32') {
  console.error('gen-proto-baseline: 仅提供 Windows 启动封装；其它平台请直接用 java 运行 ProtoGenMain --emit-baseline');
  process.exit(2);
}

const args = ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', ps1];
if (process.argv.includes('--skip-build')) args.push('-SkipBuild');
args.push('--emit-baseline');
const res = spawnSync('powershell', args, { cwd: root, stdio: 'inherit' });
process.exit(res.status ?? 1);
