/**
 * 资源加载器（外壳与 app 共用一套）。
 *
 * <h2>一次更新 = 一个事务</h2>
 * 1. 拉清单（no-cache）；
 * 2. 与本地 buildId 比对，相同即结束（一致是常态，不下载任何东西）；
 * 3. 不同的文件逐个下载并校验完整性，写进「新 build 的缓存桶」；
 * 4. 全部成功才把指针切到新 buildId（原子提交）；
 * 5. 任何一步失败都保留旧指针，旧资源仍可加载（可回退）。
 *
 * <p>指针与资源分开存：指针是 {@code localStorage} 里的一行，资源在 Cache Storage 的桶里。
 * 清单与资源请求带超时与有限重试（D6）；更新完成后由运行时统一裁剪旧桶（保留当前 + 上一代）。
 */
import { fetchVerified, fetchWithRetry, type FetchPolicy } from './integrity';
import {
  MANIFEST_SCHEMA,
  parseAppManifest,
  parseShellManifest,
  shellSatisfies,
  type AppManifest,
  type ManifestFile,
  type ShellManifest,
} from './manifest';
import { fileUrl, manifestUrl, normalizeGroup, shellManifestUrl } from './groups';

/** 元数据缓存桶（SW 状态 / 引导页副本）；裁剪 build 桶时必须保留。 */
export const META_CACHE = 'h5-meta';

/** 可注入的依赖：单测不需要真网络 / 真浏览器存储。 */
export interface LoaderEnv {
  /** 资源根，例如 {@code /h5/}。 */
  baseUrl: string;
  fetchImpl?: typeof fetch;
  /** 指针存储（localStorage 的薄封装）。 */
  pointer?: PointerStore;
  /** 资源缓存（Cache Storage 的薄封装）。 */
  cache?: AssetCache;
  /** 并发下载上限，默认 4。 */
  concurrency?: number;
  /** 单次请求超时（毫秒），默认 2000。 */
  timeoutMs?: number;
  /** 重试次数（不含首次），默认 2。 */
  retries?: number;
  /** 指数退避基数（毫秒），默认 100。 */
  retryDelayMs?: number;
  /** 测试可注入瞬时 sleep。 */
  sleep?: (ms: number) => Promise<void>;
}

/** buildId 指针存储。 */
export interface PointerStore {
  get(key: string): string | null;
  set(key: string, value: string): void;
  remove(key: string): void;
  /** 枚举已有键（按前缀清理启动记录用）；简化实现可省略。 */
  keys?(): string[];
}

/** 资源缓存。 */
export interface AssetCache {
  has(buildId: string, path: string): Promise<boolean>;
  put(buildId: string, path: string, bytes: ArrayBuffer): Promise<void>;
  /** 删掉除 keep 之外的全部桶（配额清理）。 */
  prune(keep: string[]): Promise<void>;
}

/** 一次更新检查的结果。 */
export interface UpdateResult {
  /** 是否切换到了新 build。 */
  updated: boolean;
  /** 当前生效的 buildId（未更新时是旧值）。 */
  buildId: string;
  /** 下载的字节数（未更新为 0）。 */
  downloadedBytes: number;
  /** 本次读到的清单（用于灰度/逻辑名解析与 SW 元数据同步）。 */
  manifest?: ShellManifest | AppManifest;
}

const SHELL_POINTER = 'h5.shell.buildId';

/** 外壳上一个 buildId：启动崩溃回退时指回去（空串 = 内置版本）。 */
export const SHELL_PREVIOUS = 'h5.shell.previous';

/** 外壳指针键（启动保护等外部模块共用）。 */
export const SHELL_POINTER_KEY = SHELL_POINTER;

const APP_POINTER_PREFIX = 'h5.app.buildId.';

/** 某个 app 的指针键。 */
export function appPointerKey(appId: string): string {
  return `${APP_POINTER_PREFIX}${appId}`;
}

/** 某个 app 的上一个 buildId 键。 */
export function appPreviousKey(appId: string): string {
  return `h5.app.previous.${appId}`;
}

/** localStorage 实现的指针存储。 */
export function localStoragePointer(storage: Storage = localStorage): PointerStore {
  return {
    get: (key) => storage.getItem(key),
    set: (key, value) => storage.setItem(key, value),
    remove: (key) => storage.removeItem(key),
    keys: () => {
      const result: string[] = [];
      for (let i = 0; i < storage.length; i++) {
        const key = storage.key(i);
        if (key !== null) {
          result.push(key);
        }
      }
      return result;
    },
  };
}

/**
 * 按扩展名推断响应类型。
 *
 * <p><b>为什么缓存必须带 Content-Type</b>：Cache Storage 里存的是完整 Response；
 * 用 {@code new Response(bytes)} 存出来的默认是 {@code text/plain}，
 * 浏览器加载 module script 时会因 MIME 类型不符直接拒绝执行（刷新后白屏）。
 */
export function contentTypeOf(path: string): string {
  const dot = path.lastIndexOf('.');
  const ext = dot >= 0 ? path.slice(dot).toLowerCase() : '';
  switch (ext) {
    case '.html':
    case '.htm':
      return 'text/html; charset=utf-8';
    case '.js':
    case '.mjs':
      return 'text/javascript; charset=utf-8';
    case '.css':
      return 'text/css; charset=utf-8';
    case '.json':
    case '.map':
      return 'application/json; charset=utf-8';
    case '.svg':
      return 'image/svg+xml';
    case '.png':
      return 'image/png';
    case '.jpg':
    case '.jpeg':
      return 'image/jpeg';
    case '.webp':
      return 'image/webp';
    case '.gif':
      return 'image/gif';
    case '.woff':
      return 'font/woff';
    case '.woff2':
      return 'font/woff2';
    case '.ttf':
      return 'font/ttf';
    case '.mp3':
      return 'audio/mpeg';
    case '.ogg':
      return 'audio/ogg';
    case '.wav':
      return 'audio/wav';
    case '.wasm':
      return 'application/wasm';
    default:
      return 'application/octet-stream';
  }
}

/** Cache Storage 实现的资源缓存。 */
export function cacheStorageAssets(cachesImpl: CacheStorage = caches): AssetCache {
  return {
    async has(buildId, path) {
      const cache = await cachesImpl.open(`h5-${buildId}`);
      return (await cache.match(path)) !== undefined;
    },
    async put(buildId, path, bytes) {
      const cache = await cachesImpl.open(`h5-${buildId}`);
      await cache.put(path, new Response(bytes, { headers: { 'Content-Type': contentTypeOf(path) } }));
    },
    async prune(keep) {
      // 元数据缓存不是 build 桶，必须保留（否则 SW 状态与引导页副本被一起删掉）。
      const keepNames = new Set([...keep.map((build) => `h5-${build}`), META_CACHE]);
      for (const name of await cachesImpl.keys()) {
        if (!keepNames.has(name)) {
          await cachesImpl.delete(name);
        }
      }
    },
  };
}

/** 内存实现（无浏览器环境 / 单测）。 */
export function memoryAssets(): AssetCache {
  const buckets = new Map<string, Map<string, ArrayBuffer>>();
  return {
    async has(buildId, path) {
      return buckets.get(buildId)?.has(path) ?? false;
    },
    async put(buildId, path, bytes) {
      const bucket = buckets.get(buildId) ?? new Map<string, ArrayBuffer>();
      bucket.set(path, bytes);
      buckets.set(buildId, bucket);
    },
    async prune(keep) {
      for (const name of [...buckets.keys()]) {
        if (!keep.includes(name)) {
          buckets.delete(name);
        }
      }
    },
  };
}

/** 内存指针存储（单测）。 */
export function memoryPointer(): PointerStore {
  const values = new Map<string, string>();
  return {
    get: (key) => values.get(key) ?? null,
    set: (key, value) => void values.set(key, value),
    remove: (key) => void values.delete(key),
    keys: () => [...values.keys()],
  };
}

function policyOf(env: LoaderEnv): FetchPolicy {
  const policy: FetchPolicy = {};
  if (env.timeoutMs !== undefined) {
    policy.timeoutMs = env.timeoutMs;
  }
  if (env.retries !== undefined) {
    policy.retries = env.retries;
  }
  if (env.retryDelayMs !== undefined) {
    policy.retryDelayMs = env.retryDelayMs;
  }
  if (env.sleep !== undefined) {
    policy.sleep = env.sleep;
  }
  return policy;
}

async function fetchJson(url: string, fetchImpl: typeof fetch, policy: FetchPolicy): Promise<unknown> {
  const response = await fetchWithRetry(url, fetchImpl, policy);
  return response.json();
}

/** 按并发上限逐个下载缺失文件；任一失败即整体失败。 */
async function downloadAll(
  files: ManifestFile[],
  buildId: string,
  buildRoot: string,
  env: Required<Pick<LoaderEnv, 'baseUrl'>> & {
    fetchImpl: typeof fetch;
    cache: AssetCache;
    concurrency: number;
    policy: FetchPolicy;
  },
): Promise<number> {
  const pending = [...files];
  let downloadedBytes = 0;
  const worker = async (): Promise<void> => {
    for (;;) {
      const file = pending.shift();
      if (file === undefined) {
        return;
      }
      if (await env.cache.has(buildId, file.path)) {
        continue;
      }
      const bytes = await fetchVerified(
        fileUrl(env.baseUrl, buildRoot, file.path),
        file.integrity,
        env.fetchImpl,
        env.policy,
      );
      await env.cache.put(buildId, file.path, bytes);
      downloadedBytes += bytes.byteLength;
    }
  };
  const workers = Math.max(1, Math.min(env.concurrency, pending.length));
  await Promise.all(Array.from({ length: workers }, () => worker()));
  return downloadedBytes;
}

/**
 * 只读探测外壳清单（首次启动没有指针时，boot 用它拿到 shellBuildId；
 * 不下载任何业务文件，真正的下载与切换由后台更新检查完成）。
 */
export async function peekShellManifest(
  baseUrl: string,
  env: Pick<LoaderEnv, 'fetchImpl' | 'timeoutMs' | 'retries' | 'retryDelayMs' | 'sleep'> = {},
): Promise<ShellManifest> {
  const raw = await fetchJson(shellManifestUrl(baseUrl), env.fetchImpl ?? fetch, policyOf(env as LoaderEnv));
  return parseShellManifest(raw);
}

/**
 * 检查并应用外壳更新。
 *
 * @param env 依赖注入
 * @returns 更新结果；清单不合法或下载失败时抛错，旧版本保持可用
 */
export async function updateShell(env: LoaderEnv): Promise<UpdateResult> {
  const fetchImpl = env.fetchImpl ?? fetch;
  const pointer = env.pointer ?? localStoragePointer();
  const cache = env.cache ?? cacheStorageAssets();
  const policy = policyOf(env);

  const raw = await fetchJson(shellManifestUrl(env.baseUrl), fetchImpl, policy);
  const manifest = parseShellManifest(raw);

  const current = pointer.get(SHELL_POINTER);
  if (current === manifest.shellBuildId) {
    return { updated: false, buildId: current, downloadedBytes: 0, manifest };
  }

  const downloadedBytes = await downloadAll(manifest.files, manifest.shellBuildId, `builds/${manifest.shellBuildId}`, {
    baseUrl: env.baseUrl,
    fetchImpl,
    cache,
    concurrency: env.concurrency ?? 4,
    policy,
  });
  // 先记上一个版本再切指针：切完崩溃的话，下次启动才知道该退回哪。
  pointer.set(SHELL_PREVIOUS, current ?? '');
  pointer.set(SHELL_POINTER, manifest.shellBuildId);
  return { updated: true, buildId: manifest.shellBuildId, downloadedBytes, manifest };
}

/**
 * 检查并应用某个 app 的更新。
 *
 * @param appId 应用 id
 * @param group 生效灰度组（由 {@code resolveGroup} 求得）
 * @param env   依赖注入
 * @throws 外壳版本过低、清单 appId/group 不匹配时抛错（不下载该 app 的资源）
 */
export async function updateApp(appId: string, group: string, env: LoaderEnv): Promise<UpdateResult> {
  const fetchImpl = env.fetchImpl ?? fetch;
  const pointer = env.pointer ?? localStoragePointer();
  const cache = env.cache ?? cacheStorageAssets();
  const policy = policyOf(env);
  const shellBuildId = pointer.get(SHELL_POINTER) ?? '';

  const raw = await fetchJson(manifestUrl(env.baseUrl, appId, group), fetchImpl, policy);
  const manifest = parseAppManifest(raw);
  if (manifest.appId !== appId) {
    throw new Error(`清单 appId 不匹配：期望 ${appId}，实际 ${manifest.appId}`);
  }
  const normalizedExpected = normalizeGroup(group);
  if (normalizeGroup(manifest.group) !== normalizedExpected) {
    throw new Error(`清单 group 不匹配：期望 ${normalizedExpected}，实际 ${manifest.group}`);
  }
  if (!shellSatisfies(shellBuildId, manifest.minShell)) {
    throw new Error(`外壳版本过低（当前 ${shellBuildId || '无'}，要求 ${manifest.minShell ?? ''}），请刷新页面`);
  }

  const key = `${APP_POINTER_PREFIX}${appId}`;
  const current = pointer.get(key);
  if (current === manifest.buildId) {
    return { updated: false, buildId: current, downloadedBytes: 0, manifest };
  }

  const downloadedBytes = await downloadAll(
    manifest.files,
    manifest.buildId,
    `apps/${appId}/builds/${manifest.buildId}`,
    { baseUrl: env.baseUrl, fetchImpl, cache, concurrency: env.concurrency ?? 4, policy },
  );
  pointer.set(appPreviousKey(appId), current ?? '');
  pointer.set(key, manifest.buildId);
  return { updated: true, buildId: manifest.buildId, downloadedBytes, manifest };
}

/** 读当前生效的 shell / app buildId（未更新过为 null / 缺省）。 */
export function currentBuildIds(
  appIds: readonly string[],
  pointer: PointerStore = localStoragePointer(),
): { shell: string | null; apps: Record<string, string> } {
  const shell = pointer.get(SHELL_POINTER);
  const apps: Record<string, string> = {};
  for (const appId of appIds) {
    const value = pointer.get(`${APP_POINTER_PREFIX}${appId}`);
    if (value !== null) {
      apps[appId] = value;
    }
  }
  return { shell, apps };
}

/**
 * 裁剪缓存时保留的 buildId：当前生效 + 上一代（外壳与各 app 各自保留）。
 * 旧桶是回滚的落点，不能在新版本下载完成前删掉。
 */
export function keepBuckets(appIds: readonly string[], pointer: PointerStore = localStoragePointer()): string[] {
  const keep = new Set<string>();
  const shell = pointer.get(SHELL_POINTER);
  if (shell !== null && shell !== '') {
    keep.add(shell);
  }
  const shellPrevious = pointer.get(SHELL_PREVIOUS);
  if (shellPrevious !== null && shellPrevious !== '') {
    keep.add(shellPrevious);
  }
  for (const appId of appIds) {
    const current = pointer.get(appPointerKey(appId));
    if (current !== null && current !== '') {
      keep.add(current);
    }
    const previous = pointer.get(appPreviousKey(appId));
    if (previous !== null && previous !== '') {
      keep.add(previous);
    }
  }
  return [...keep];
}

/** 当前清单 schema（供构建脚本与运行时共享同一个常量）。 */
export const SCHEMA = MANIFEST_SCHEMA;
