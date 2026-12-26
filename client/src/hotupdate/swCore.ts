/**
 * Service Worker 的纯逻辑核心（可单测；{@code boot/sw.ts} 只做事件接线）。
 *
 * <h2>按 build 桶服务</h2>
 * 业务资源 URL 形如：
 * <pre>
 * /h5/builds/&lt;shellBuildId&gt;/assets/index-x.js
 * /h5/apps/&lt;appId&gt;/builds/&lt;buildId&gt;/assets/bg.png
 * </pre>
 * 桶名只看 URL 里的 buildId：命中当前或旧 build 的桶都直接返回，
 * 同一个页面里的资源不会混到另一个 build 的桶；未命中才走网络，
 * 且只有在元数据里有 integrity 时才校验并写桶（绝不把未校验的字节放进缓存）。
 *
 * <h2>导航回固定引导页</h2>
 * 任何导航请求都返回 {@code /h5/index.html}（网络优先，离线回缓存副本），
 * 由引导脚本再按生效 buildId 加载业务入口。
 */
import { verifyIntegrity } from './integrity';
import { META_CACHE } from './loader';

/** 引导脚本同步给 SW 的消息类型。 */
export const SW_MESSAGE_SET_ACTIVE = 'SET_ACTIVE';

/** SW 元数据在 {@code h5-meta} 桶里的键。 */
export const SW_STATE_KEY = '__h5_state__';
export const BOOT_PAGE_CACHE_KEY = '__h5_boot_page__';

/** 一个 build 的有效文件与 integrity（路径 → SRI）。 */
export interface SwBuildState {
  buildId: string;
  files: Record<string, string>;
}

/** 当前生效状态：外壳 + 各 app。 */
export interface SwState {
  shell: SwBuildState | null;
  apps: Record<string, SwBuildState>;
}

/** 业务资源 URL 的解析结果。 */
export interface BuildTarget {
  kind: 'shell' | 'app';
  appId?: string;
  buildId: string;
  /** 相对该 build 根的路径（也是桶内缓存键）。 */
  path: string;
}

/** 空状态。 */
export function emptySwState(): SwState {
  return { shell: null, apps: {} };
}

/** 解析业务资源路径；不是 build 请求时返回 null。 */
export function parseBuildTarget(pathname: string, scopePath = '/h5/'): BuildTarget | null {
  if (!pathname.startsWith(scopePath)) {
    return null;
  }
  const relative = pathname.slice(scopePath.length);
  const shell = /^builds\/([^/]+)\/(.+)$/.exec(relative);
  if (shell !== null && shell[1] !== undefined && shell[2] !== undefined) {
    return { kind: 'shell', buildId: decodeURIComponent(shell[1]), path: decodeURIComponent(shell[2]) };
  }
  const app = /^apps\/([^/]+)\/builds\/([^/]+)\/(.+)$/.exec(relative);
  if (app !== null && app[1] !== undefined && app[2] !== undefined && app[3] !== undefined) {
    return {
      kind: 'app',
      appId: decodeURIComponent(app[1]),
      buildId: decodeURIComponent(app[2]),
      path: decodeURIComponent(app[3]),
    };
  }
  return null;
}

/** 把不可信 JSON 规范成 {@link SwState}（坏数据按空处理）。 */
export function normalizeSwState(raw: unknown): SwState {
  if (raw === null || typeof raw !== 'object') {
    return emptySwState();
  }
  const record = raw as Record<string, unknown>;
  const toBuild = (value: unknown): SwBuildState | null => {
    if (value === null || typeof value !== 'object') {
      return null;
    }
    const item = value as Record<string, unknown>;
    if (typeof item.buildId !== 'string' || item.buildId === '' || item.files === null || typeof item.files !== 'object') {
      return null;
    }
    const files: Record<string, string> = {};
    for (const [path, integrity] of Object.entries(item.files as Record<string, unknown>)) {
      if (typeof integrity === 'string') {
        files[path] = integrity;
      }
    }
    return { buildId: item.buildId, files };
  };
  const shell = toBuild(record.shell);
  const apps: Record<string, SwBuildState> = {};
  if (record.apps !== null && typeof record.apps === 'object') {
    for (const [appId, value] of Object.entries(record.apps as Record<string, unknown>)) {
      const build = toBuild(value);
      if (build !== null) {
        apps[appId] = build;
      }
    }
  }
  return { shell, apps };
}

/** 读 SW 元数据里的生效状态。 */
export async function loadSwState(cachesImpl: CacheStorage): Promise<SwState> {
  try {
    const meta = await cachesImpl.open(META_CACHE);
    const response = await meta.match(SW_STATE_KEY);
    if (response === undefined) {
      return emptySwState();
    }
    return normalizeSwState(await response.json());
  } catch {
    return emptySwState();
  }
}

/** 持久化 SW 生效状态。 */
export async function saveSwState(cachesImpl: CacheStorage, state: SwState): Promise<void> {
  const meta = await cachesImpl.open(META_CACHE);
  await meta.put(SW_STATE_KEY, new Response(JSON.stringify(state), {
    headers: { 'Content-Type': 'application/json' },
  }));
}

/** 某个解析目标的完整性（只对当前生效 build 有元数据）。 */
export function integrityFor(state: SwState, target: BuildTarget): string | undefined {
  if (target.kind === 'shell') {
    return state.shell !== null && state.shell.buildId === target.buildId ? state.shell.files[target.path] : undefined;
  }
  if (target.appId === undefined) {
    return undefined;
  }
  const app = state.apps[target.appId];
  return app !== undefined && app.buildId === target.buildId ? app.files[target.path] : undefined;
}

/** 缓存桶名（与 loader 的 {@code h5-${buildId}} 一致）。 */
export function bucketNameOf(buildId: string): string {
  return `h5-${buildId}`;
}

/** 可注入的 SW 运行环境。 */
export interface SwEnv {
  caches: CacheStorage;
  fetchImpl: typeof fetch;
  getState(): Promise<SwState>;
  /** scope 路径，默认 {@code /h5/}。 */
  scopePath?: string;
  verify?(bytes: ArrayBuffer, integrity: string): Promise<boolean>;
  incMetric?(name: string): void;
}

async function respondNavigate(env: SwEnv, request: Request, url: URL): Promise<Response> {
  const scopePath = env.scopePath ?? '/h5/';
  if (!url.pathname.startsWith(scopePath)) {
    return env.fetchImpl(request);
  }
  const bootUrl = new URL('index.html', `${url.origin}${scopePath}`).href;
  try {
    const fresh = await env.fetchImpl(bootUrl, { cache: 'no-cache' });
    if (fresh.ok) {
      try {
        const meta = await env.caches.open(META_CACHE);
        await meta.put(BOOT_PAGE_CACHE_KEY, fresh.clone());
      } catch {
        // 缓存写失败不影响本次返回
      }
      return fresh;
    }
  } catch {
    // 离线：回缓存副本
  }
  try {
    const meta = await env.caches.open(META_CACHE);
    const cached = await meta.match(BOOT_PAGE_CACHE_KEY);
    if (cached !== undefined) {
      return cached;
    }
  } catch {
    // 忽略缓存读取失败
  }
  return new Response('离线且没有缓存的引导页', { status: 503 });
}

/**
 * 创建 fetch 处理器。
 *
 * <p>依赖全部注入：真实 SW 用 Cache Storage + 网络；单测用内存假实现。
 */
export function createSwHandler(env: SwEnv): (request: Request) => Promise<Response> {
  const verify = env.verify ?? verifyIntegrity;
  const scopePath = env.scopePath ?? '/h5/';
  return async (request: Request): Promise<Response> => {
    const url = new URL(request.url);
    if (request.mode === 'navigate') {
      return respondNavigate(env, request, url);
    }
    const target = parseBuildTarget(url.pathname, scopePath);
    if (target === null) {
      return env.fetchImpl(request);
    }
    const cache = await env.caches.open(bucketNameOf(target.buildId));
    const hit = await cache.match(target.path);
    if (hit !== undefined) {
      return hit;
    }
    let response: Response;
    try {
      response = await env.fetchImpl(request);
    } catch {
      return new Response('离线且本地没有该资源', { status: 504 });
    }
    if (!response.ok) {
      return response;
    }
    const state = await env.getState();
    const integrity = integrityFor(state, target);
    if (integrity === undefined) {
      // 非当前生效 build 且未命中缓存：只透传，不写桶（避免未校验字节进入缓存）
      return response;
    }
    const bytes = await response.arrayBuffer();
    if (!(await verify(bytes, integrity))) {
      env.incMetric?.('h5_update_integrity_rejected');
      return new Response('资源完整性校验失败', { status: 502 });
    }
    const headers = new Headers(response.headers);
    await cache.put(target.path, new Response(bytes.slice(0), { status: 200, headers }));
    return new Response(bytes, { status: response.status, statusText: response.statusText, headers });
  };
}
