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
 */
import { fetchVerified } from './integrity';
import {
  MANIFEST_SCHEMA,
  parseAppManifest,
  parseShellManifest,
  shellSatisfies,
  type ManifestFile,
} from './manifest';
import { fileUrl, manifestUrl, shellManifestUrl } from './groups';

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
}

/** buildId 指针存储。 */
export interface PointerStore {
  get(key: string): string | null;
  set(key: string, value: string): void;
  remove(key: string): void;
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
  };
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
      await cache.put(path, new Response(bytes));
    },
    async prune(keep) {
      const keepNames = new Set(keep.map((build) => `h5-${build}`));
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
  };
}

async function fetchJson(url: string, fetchImpl: typeof fetch): Promise<unknown> {
  const response = await fetchImpl(url, { cache: 'no-cache' });
  if (!response.ok) {
    throw new Error(`清单拉取失败 ${response.status}：${url}`);
  }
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
      const bytes = await fetchVerified(fileUrl(env.baseUrl, buildRoot, file.path), file.integrity, env.fetchImpl);
      await env.cache.put(buildId, file.path, bytes);
      downloadedBytes += bytes.byteLength;
    }
  };
  const workers = Math.max(1, Math.min(env.concurrency, pending.length));
  await Promise.all(Array.from({ length: workers }, () => worker()));
  return downloadedBytes;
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

  const raw = await fetchJson(shellManifestUrl(env.baseUrl), fetchImpl);
  const manifest = parseShellManifest(raw);

  const current = pointer.get(SHELL_POINTER);
  if (current === manifest.shellBuildId) {
    return { updated: false, buildId: current, downloadedBytes: 0 };
  }

  const downloadedBytes = await downloadAll(manifest.files, manifest.shellBuildId, `builds/${manifest.shellBuildId}`, {
    baseUrl: env.baseUrl,
    fetchImpl,
    cache,
    concurrency: env.concurrency ?? 4,
  });
  // 先记上一个版本再切指针：切完崩溃的话，下次启动才知道该退回哪。
  pointer.set(SHELL_PREVIOUS, current ?? '');
  pointer.set(SHELL_POINTER, manifest.shellBuildId);
  return { updated: true, buildId: manifest.shellBuildId, downloadedBytes };
}

/**
 * 检查并应用某个 app 的更新。
 *
 * @param appId 应用 id
 * @param group 生效灰度组（由 {@code resolveGroup} 求得）
 * @param env   依赖注入
 * @throws 外壳版本过低时抛错（不下载该 app 的资源）
 */
export async function updateApp(appId: string, group: string, env: LoaderEnv): Promise<UpdateResult> {
  const fetchImpl = env.fetchImpl ?? fetch;
  const pointer = env.pointer ?? localStoragePointer();
  const cache = env.cache ?? cacheStorageAssets();
  const shellBuildId = pointer.get(SHELL_POINTER) ?? '';

  const raw = await fetchJson(manifestUrl(env.baseUrl, appId, group), fetchImpl);
  const manifest = parseAppManifest(raw);
  if (manifest.appId !== appId) {
    throw new Error(`清单 appId 不匹配：期望 ${appId}，实际 ${manifest.appId}`);
  }
  if (!shellSatisfies(shellBuildId, manifest.minShell)) {
    throw new Error(`外壳版本过低（当前 ${shellBuildId || '无'}，要求 ${manifest.minShell ?? ''}），请刷新页面`);
  }

  const key = `${APP_POINTER_PREFIX}${appId}`;
  const current = pointer.get(key);
  if (current === manifest.buildId) {
    return { updated: false, buildId: current, downloadedBytes: 0 };
  }

  const downloadedBytes = await downloadAll(
    manifest.files,
    manifest.buildId,
    `apps/${appId}/builds/${manifest.buildId}`,
    { baseUrl: env.baseUrl, fetchImpl, cache, concurrency: env.concurrency ?? 4 },
  );
  pointer.set(appPreviousKey(appId), current ?? '');
  pointer.set(key, manifest.buildId);
  return { updated: true, buildId: manifest.buildId, downloadedBytes };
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

/** 当前清单 schema（供构建脚本与运行时共享同一个常量）。 */
export const SCHEMA = MANIFEST_SCHEMA;
