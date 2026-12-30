#!/usr/bin/env node
/**
 * S3 协议门禁（CI / 本地提交前）：调用 `ProtoGenMain --check`。
 *
 * 与既有契约测试并行执行，任何一项失败禁止合入。校验内容（与网页 `/api/check` 同一入口）：
 *  1. `@req/@resp/@req-oneway/@push` 成对关系与跨文件 cmd 重号；
 *  2. 字段号基线 `proto/baseline/field-numbers.txt`：删字段 / 改字段名 / 改号 / 改类型 / 复用已发布号即拒绝；
 *  3. cmd 第一段必须在 `proto/README.md` 号段表登记且状态为「已用」；
 *  4. 磁盘上的 `.ds` 与 `mapping/*.xml` 与 `.proto` 一致。
 *
 * 用法：`node scripts/check-proto-gate.mjs [--skip-build]`
 * 默认先构建 `tools/proto-gen`（保证跑的是当前源码），`--skip-build` 复用上次编译产物。
 */
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(scriptDir, '..');
const ps1 = path.join(root, 'tools', 'proto-gen', 'proto-gen.ps1');

if (process.platform !== 'win32') {
  console.error('check-proto-gate: 仅提供 Windows 启动封装；其它平台请直接用 java 运行 ProtoGenMain --check');
  process.exit(2);
}

const args = ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', ps1];
if (process.argv.includes('--skip-build')) args.push('-SkipBuild');
args.push('--check');
const res = spawnSync('powershell', args, { cwd: root, stdio: 'inherit' });
process.exit(res.status ?? 1);
