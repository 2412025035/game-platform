/**
 * 构建后生成热更清单与内容寻址目录（R0/A0）。
 *
 * <p>用法：
 * <pre>
 * node scripts/gen-hotupdate.mjs --dist client/dist --out h5-dist --boot client/boot-dist --shell --apps doudizhu
 * node scripts/gen-hotupdate.mjs --dist client/dist --out h5-dist --app doudizhu --groups default,canary-a,canary-b
 * </pre>
 *
 * <h2>A0：引导层与业务层拆分</h2>
 * <ul>
 *   <li>{@code --boot <dir>}：把固定引导层的 {@code index.html / boot.js / sw.js} 复制到输出根（不哈希）；</li>
 *   <li>业务层始终按 buildId 归档到 {@code builds/<shellBuildId>/} 或 {@code apps/<appId>/builds/<buildId>/}；</li>
 *   <li>{@code --groups a,b,c}：一次生成多组 app 清单（只改清单里的 {@code group} 字段，文件与哈希不变）；</li>
 *   <li>{@code --logical-map <json>}：可选，{@code { "table/bg": "assets/bg-xxx.png" }} 为 B 类资源写 {@code logical}。</li>
 * </ul>
 *
 * <h2>为什么不重命名产物文件</h2>
 * Vite 产出的文件名已经带内容哈希（{@code index-CjjcyStl.js}），且 {@code index.html} 里写死了这些引用。
 * 若在清单阶段再改一次名，就必须同步改写 HTML / JS / CSS 里的引用，任何漏改都是运行时 404。
 * 所以这里保留构建产物原路径，只用 sha256 记录完整性；「内容不变则文件名不变」由构建工具保证。
 *
 * <h2>为什么不覆盖旧 build</h2>
 * {@code builds/<buildId>/} 只增不删：回滚就是把清单指针指回旧的 buildId，不需要重新上传任何东西。
 *
 * <h2>为什么 buildId 里同时有内容根哈希和时间戳</h2>
 * 内容根哈希保证「同样的产物 → 同样的哈希」，时间戳则让人一眼看出发布先后。
 * 因此同一份产物重复发布会得到一个**新** buildId（不是幂等的）；
 * 需要幂等时以清单里的文件哈希为准，客户端按文件哈希去重，不会重复下载。
 */
import { createHash } from 'node:crypto';
import { copyFileSync, existsSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join, sep } from 'node:path';

const SCHEMA = 2;

/** @param {string[]} argv */
function parseArgs(argv) {
  /** @type {Record<string, string | boolean>} */
  const args = {};
  for (let i = 0; i < argv.length; i++) {
    const token = argv[i];
    if (!token.startsWith('--')) {
      continue;
    }
    const name = token.slice(2);
    const next = argv[i + 1];
    if (next !== undefined && !next.startsWith('--')) {
      args[name] = next;
      i++;
    } else {
      args[name] = true;
    }
  }
  return args;
}

/** 递归列出目录下所有文件（相对路径，统一用 /）。 */
function walk(dir) {
  /** @type {string[]} */
  const result = [];
  for (const name of readdirSync(dir)) {
    const full = join(dir, name);
    if (statSync(full).isDirectory()) {
      result.push(...walk(full).map((child) => `${name}/${child}`));
    } else {
      result.push(name);
    }
  }
  return result;
}

function sha256Base64(bytes) {
  return createHash('sha256').update(bytes).digest('base64');
}

/** buildId：时间戳 + 全部 (路径, 哈希) 的根哈希，便于人读又保证内容唯一（重复发布会得到新 id）。 */
function buildIdOf(prefix, files) {
  const root = createHash('sha256');
  for (const file of [...files].sort((a, b) => a.path.localeCompare(b.path))) {
    root.update(file.path).update('\0').update(file.integrity);
  }
  const stamp = new Date().toISOString().replace(/[-:]/g, '').replace(/\..*$/, '').replace('T', '-');
  return `${prefix}-${stamp}-${root.digest('hex').slice(0, 6)}`;
}

/**
 * 扫描产物目录，得到文件条目。
 * @param {string} dist 源目录
 */
function collect(dist) {
  /** @type {{path: string, integrity: string, size: number, source: string}[]} */
  const files = [];
  for (const rel of walk(dist)) {
    const source = join(dist, rel.split('/').join(sep));
    const bytes = readFileSync(source);
    files.push({
      path: rel,
      integrity: `sha256-${sha256Base64(bytes)}`,
      size: bytes.byteLength,
      source,
    });
  }
  return files;
}

function writeJson(path, value) {
  mkdirSync(dirname(path), { recursive: true });
  writeFileSync(path, `${JSON.stringify(value, null, 2)}\n`, 'utf8');
}

const args = parseArgs(process.argv.slice(2));
const dist = typeof args.dist === 'string' ? args.dist : 'client/dist';
const out = typeof args.out === 'string' ? args.out : 'h5-dist';
if (!existsSync(dist)) {
  console.error(`产物目录不存在：${dist}`);
  process.exit(1);
}

const isShell = args.shell === true;
const appId = typeof args.app === 'string' ? args.app : 'doudizhu';
const group = typeof args.group === 'string' ? args.group : 'default';
const groups = typeof args.groups === 'string'
  ? args.groups.split(',').map((item) => item.trim()).filter(Boolean)
  : [group];

/** 可选：逻辑名 → 产物路径（B 类资源）。 */
function logicalByPath() {
  if (typeof args['logical-map'] !== 'string') {
    return new Map();
  }
  const mapping = JSON.parse(readFileSync(args['logical-map'], 'utf8'));
  const result = new Map();
  for (const [logical, path] of Object.entries(mapping)) {
    result.set(String(path), String(logical));
  }
  return result;
}

const entries = collect(dist);
const logical = logicalByPath();
const files = entries.map(({ path, integrity, size }) => {
  const file = { path, integrity, size };
  if (path === 'index.html') {
    file.entry = true;
  }
  if (logical.has(path)) {
    file.logical = logical.get(path);
  }
  return file;
});
const buildId = isShell ? buildIdOf('b-shell', files) : buildIdOf(`b-${appId}`, files);
const buildRoot = isShell ? join(out, 'builds', buildId) : join(out, 'apps', appId, 'builds', buildId);

for (const entry of entries) {
  const target = join(buildRoot, entry.path.split('/').join(sep));
  if (!existsSync(target)) {
    mkdirSync(dirname(target), { recursive: true });
    copyFileSync(entry.source, target);
  }
}

// A0：固定引导层（index.html / boot.js / sw.js）复制到输出根，不哈希、不归档。
if (typeof args.boot === 'string') {
  const bootDir = args.boot;
  for (const name of ['index.html', 'boot.js', 'sw.js']) {
    const source = join(bootDir, name);
    if (!existsSync(source)) {
      console.error(`引导层缺少文件：${source}`);
      process.exit(1);
    }
    const target = join(out, name);
    mkdirSync(dirname(target), { recursive: true });
    copyFileSync(source, target);
  }
  console.log(`引导层已复制：${bootDir} → ${out}/（index.html / boot.js / sw.js）`);
}

if (isShell) {
  const shellBuildId = buildId;
  writeJson(join(out, 'manifest.json'), {
    schema: SCHEMA,
    shellBuildId,
    apps: typeof args.apps === 'string' ? args.apps.split(',').filter(Boolean) : [],
    files,
  });
  console.log(`外壳清单：${shellBuildId}（${files.length} 个文件）→ ${join(out, 'manifest.json')}`);
} else {
  for (const targetGroup of groups) {
    /** @type {Record<string, unknown>} */
    const manifest = { schema: SCHEMA, appId, buildId, group: targetGroup, files };
    if (typeof args.minShell === 'string') {
      manifest.minShell = args.minShell;
    }
    const manifestPath = join(out, 'apps', appId, 'g', targetGroup, 'manifest.json');
    writeJson(manifestPath, manifest);
    console.log(`应用清单：${appId} group=${targetGroup} build=${buildId}（${files.length} 个文件）→ ${manifestPath}`);
  }
}
