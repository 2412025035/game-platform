import { createHash } from 'node:crypto';

import { describe, expect, it } from 'vitest';

import {
  BOOT_PAGE_CACHE_KEY,
  bucketNameOf,
  createSwHandler,
  loadSwState,
  normalizeSwState,
  parseBuildTarget,
  saveSwState,
  type SwEnv,
  type SwState,
} from '../src/hotupdate/swCore';

function sri(bytes: Buffer): string {
  return `sha256-${createHash('sha256').update(bytes).digest('base64')}`;
}

/** 最小内存 Cache / CacheStorage 假实现（只覆盖 SW 用到的 API）。 */
class FakeCache {
  readonly entries = new Map<string, Response>();

  async match(key: string | Request): Promise<Response | undefined> {
    const found = this.entries.get(String(key));
    return found?.clone();
  }

  async put(key: string | Request, response: Response): Promise<void> {
    this.entries.set(String(key), response.clone());
  }
}

class FakeCaches {
  readonly buckets = new Map<string, FakeCache>();

  async open(name: string): Promise<FakeCache> {
    let bucket = this.buckets.get(name);
    if (bucket === undefined) {
      bucket = new FakeCache();
      this.buckets.set(name, bucket);
    }
    return bucket;
  }

  async keys(): Promise<string[]> {
    return [...this.buckets.keys()];
  }

  async delete(name: string): Promise<boolean> {
    return this.buckets.delete(name);
  }
}

const JS = Buffer.from('console.log("build");');
const BOOT_HTML = Buffer.from('<!doctype html><script type="module" src="./boot.js"></script>');

function makeEnv(state: SwState, routes: Record<string, () => Response | Promise<Response>>) {
  const caches = new FakeCaches();
  const requests: string[] = [];
  const metrics: string[] = [];
  const env: SwEnv = {
    caches: caches as unknown as CacheStorage,
    fetchImpl: (async (input: RequestInfo | URL) => {
      const url = input instanceof Request ? input.url : String(input);
      requests.push(url);
      const route = routes[url];
      if (route === undefined) {
        return new Response('not found', { status: 404 });
      }
      return route();
    }) as typeof fetch,
    getState: async () => state,
    scopePath: '/h5/',
    incMetric: (name) => metrics.push(name),
  };
  return { env, caches, requests, metrics };
}

describe('swCore：路径解析与状态', () => {
  it('解析外壳 / 应用 build 路径，非 build 请求返回 null', () => {
    expect(parseBuildTarget('/h5/builds/b-shell-1/assets/index.js')).toEqual({
      kind: 'shell', buildId: 'b-shell-1', path: 'assets/index.js',
    });
    expect(parseBuildTarget('/h5/apps/doudizhu/builds/b-ddz-1/assets/bg.png')).toEqual({
      kind: 'app', appId: 'doudizhu', buildId: 'b-ddz-1', path: 'assets/bg.png',
    });
    expect(parseBuildTarget('/h5/manifest.json')).toBeNull();
    expect(parseBuildTarget('/other/builds/x/y')).toBeNull();
  });

  it('状态可持久化并从坏数据中安全回退', async () => {
    const caches = new FakeCaches() as unknown as CacheStorage;
    const state: SwState = {
      shell: { buildId: 'b-shell-1', files: { 'index.html': sri(JS) } },
      apps: { doudizhu: { buildId: 'b-ddz-1', files: {} } },
    };
    await saveSwState(caches, state);
    expect(await loadSwState(caches)).toEqual(state);
    expect(normalizeSwState({ shell: { buildId: 1 }, apps: null })).toEqual({ shell: null, apps: {} });
    expect(normalizeSwState('oops')).toEqual({ shell: null, apps: {} });
  });
});

describe('swCore：按 build 桶服务（命中 / 校验 / 旧版本不混用）', () => {
  const activeState: SwState = {
    shell: { buildId: 'b-shell-2', files: { 'assets/index.js': sri(JS) } },
    apps: {},
  };

  it('缓存命中直接返回，不走网络', async () => {
    const { env, caches, requests } = makeEnv(activeState, {
      'https://h5.test/h5/builds/b-shell-2/assets/index.js': () => new Response(new Uint8Array(JS)),
    });
    const bucket = await caches.open(bucketNameOf('b-shell-2'));
    await bucket.put('assets/index.js', new Response(new Uint8Array(JS)));
    const handler = createSwHandler(env);
    const response = await handler(new Request('https://h5.test/h5/builds/b-shell-2/assets/index.js'));
    expect(response.status).toBe(200);
    expect(Buffer.from(await response.arrayBuffer()).toString()).toBe(JS.toString());
    expect(requests).toEqual([]);
  });

  it('未命中：网络下载 + SRI 校验通过才写桶', async () => {
    const { env, caches, requests } = makeEnv(activeState, {
      'https://h5.test/h5/builds/b-shell-2/assets/index.js': () => new Response(new Uint8Array(JS)),
    });
    const handler = createSwHandler(env);
    const first = await handler(new Request('https://h5.test/h5/builds/b-shell-2/assets/index.js'));
    expect(first.status).toBe(200);
    const bucket = await caches.open(bucketNameOf('b-shell-2'));
    expect(bucket.entries.has('assets/index.js')).toBe(true);
    // 第二次命中缓存，不再请求网络
    await handler(new Request('https://h5.test/h5/builds/b-shell-2/assets/index.js'));
    expect(requests.length).toBe(1);
  });

  it('篡改字节被拒（502）且不写入缓存', async () => {
    const { env, caches, metrics } = makeEnv(activeState, {
      'https://h5.test/h5/builds/b-shell-2/assets/index.js': () => new Response('tampered'),
    });
    const handler = createSwHandler(env);
    const response = await handler(new Request('https://h5.test/h5/builds/b-shell-2/assets/index.js'));
    expect(response.status).toBe(502);
    const bucket = await caches.open(bucketNameOf('b-shell-2'));
    expect(bucket.entries.has('assets/index.js')).toBe(false);
    expect(metrics).toContain('h5_update_integrity_rejected');
  });

  it('旧 build 桶命中自己的缓存，不与当前生效 build 混用', async () => {
    const { env, caches, requests } = makeEnv(activeState, {
      'https://h5.test/h5/builds/b-shell-2/assets/index.js': () => new Response(new Uint8Array(JS)),
    });
    const oldBucket = await caches.open(bucketNameOf('b-shell-1'));
    await oldBucket.put('assets/index.js', new Response('old-build'));
    const handler = createSwHandler(env);

    const oldResponse = await handler(new Request('https://h5.test/h5/builds/b-shell-1/assets/index.js'));
    expect(await oldResponse.text()).toBe('old-build');
    expect(requests).toEqual([]);

    // 新 build 不命中旧桶，仍按自己的桶/网络获取（并校验完整性）
    const newResponse = await handler(new Request('https://h5.test/h5/builds/b-shell-2/assets/index.js'));
    expect(Buffer.from(await newResponse.arrayBuffer()).toString()).toBe(JS.toString());
  });

  it('旧 build 未命中且无完整性元数据：透传网络但不写缓存', async () => {
    const { env, caches, requests } = makeEnv(activeState, {
      'https://h5.test/h5/builds/b-shell-1/assets/index.js': () => new Response('legacy'),
    });
    const handler = createSwHandler(env);
    const response = await handler(new Request('https://h5.test/h5/builds/b-shell-1/assets/index.js'));
    expect(await response.text()).toBe('legacy');
    expect(requests.length).toBe(1);
    const oldBucket = await caches.open(bucketNameOf('b-shell-1'));
    expect(oldBucket.entries.has('assets/index.js')).toBe(false);
  });
});

describe('swCore：导航回固定引导页', () => {
  it('导航请求返回引导页并缓存副本；断网时回缓存副本', async () => {
    let online = true;
    const { env, caches } = makeEnv({ shell: null, apps: {} }, {
      'https://h5.test/h5/index.html': () => {
        if (!online) {
          throw new Error('offline');
        }
        return new Response(new Uint8Array(BOOT_HTML), { status: 200 });
      },
    });
    const handler = createSwHandler(env);
    const nav = { url: 'https://h5.test/h5/game', mode: 'navigate' } as unknown as Request;
    const first = await handler(nav);
    expect(await first.text()).toContain('boot.js');
    const meta = await caches.open('h5-meta');
    expect(meta.entries.has(BOOT_PAGE_CACHE_KEY)).toBe(true);

    online = false;
    const second = await handler(nav);
    expect(second.status).toBe(200);
    expect(await second.text()).toContain('boot.js');
  });
});
