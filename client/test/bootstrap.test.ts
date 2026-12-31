import { beforeEach, describe, expect, it } from 'vitest';

import { getCanaryGroup, setAssetGroupOverride, setCanaryGroup } from '../src/hotupdate/prefs';
import { beginBootSession, groupForApp, markHealthy, rememberCanaryGroup } from '../src/hotupdate/bootstrap';
import { readBootRecord } from '../src/hotupdate/bootGuard';
import { memoryPointer } from '../src/hotupdate/loader';
import {
  applyZonesCanaryGroup,
  currentClientAssetBuild,
  fetchZones,
  syncCanaryGroupFromLogin,
  zonesUrl,
} from '../src/sdk/loginGateway';

describe('bootstrap：启动会话（按指针键分桶 + 健康清除）', () => {
  it('连续失败 3 次回退到上一个版本并重新登记本次启动', () => {
    const pointer = memoryPointer();
    pointer.set('h5.shell.buildId', 'b-shell-2');
    pointer.set('h5.shell.previous', 'b-shell-1');
    pointer.set('h5.app.buildId.doudizhu', 'b-ddz-2');
    pointer.set('h5.app.previous.doudizhu', 'b-ddz-1');

    beginBootSession(['doudizhu'], pointer);
    expect(readBootRecord(pointer, 'h5.shell.buildId')?.attempts).toBe(1);
    expect(readBootRecord(pointer, 'h5.app.buildId.doudizhu')?.attempts).toBe(1);

    beginBootSession(['doudizhu'], pointer);
    beginBootSession(['doudizhu'], pointer);
    expect(readBootRecord(pointer, 'h5.shell.buildId')?.attempts).toBe(3);
    // 第 4 次启动前回退，再以回退后的 build 重新计数（attempts 回到 1）
    const recovered = beginBootSession(['doudizhu'], pointer);
    expect(recovered).toEqual(expect.arrayContaining([
      { key: 'h5.shell.buildId', rolledBackTo: 'b-shell-1' },
      { key: 'h5.app.buildId.doudizhu', rolledBackTo: 'b-ddz-1' },
    ]));
    expect(pointer.get('h5.shell.buildId')).toBe('b-shell-1');
    expect(pointer.get('h5.app.buildId.doudizhu')).toBe('b-ddz-1');
    expect(readBootRecord(pointer, 'h5.shell.buildId')?.attempts).toBe(1);
  });

  it('挂载成功后 markHealthy 清除全部启动键', () => {
    const pointer = memoryPointer();
    pointer.set('h5.shell.buildId', 'b-shell-1');
    pointer.set('h5.app.buildId.doudizhu', 'b-ddz-1');
    beginBootSession(['doudizhu'], pointer);
    markHealthy(pointer);
    expect(readBootRecord(pointer, 'h5.shell.buildId')).toBeNull();
    expect(readBootRecord(pointer, 'h5.app.buildId.doudizhu')).toBeNull();
  });
});

describe('A3：登录网关 canaryGroup 打通到资源分组', () => {
  beforeEach(() => {
    setCanaryGroup('default');
    setAssetGroupOverride('doudizhu', null);
  });

  it('zonesUrl 按环境拼接', () => {
    expect(zonesUrl('http://gw.example/', '1')).toBe('http://gw.example/login/1/zones');
  });

  it('登录网关回显灰度组 → 本地偏好 → groupForApp 默认跟随', async () => {
    const calls: { url: string; body: unknown }[] = [];
    const fakeFetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      calls.push({ url: String(input), body: JSON.parse(String(init?.body ?? '{}')) });
      return new Response(JSON.stringify({ zones: [], canaryGroup: 'canary-a' }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    }) as typeof fetch;

    const view = await fetchZones('1', { loginTicket: 'ticket-1', clientVersion: 'h5-ddz-0.1' }, {
      baseUrl: 'http://gw.example',
      fetchImpl: fakeFetch,
    });
    expect(view.canaryGroup).toBe('canary-a');
    expect(calls[0]?.url).toBe('http://gw.example/login/1/zones');
    expect(calls[0]?.body).toEqual({ loginTicket: 'ticket-1', clientVersion: 'h5-ddz-0.1' });
    expect(getCanaryGroup()).toBe('canary-a');
    expect(groupForApp('doudizhu')).toBe('canary-a');

    // 显式 assetGroup 覆盖优先于账号灰度组
    setAssetGroupOverride('doudizhu', 'exp-1');
    expect(groupForApp('doudizhu')).toBe('exp-1');
    setAssetGroupOverride('doudizhu', null);
    expect(groupForApp('doudizhu')).toBe('canary-a');
  });

  it('syncCanaryGroupFromLogin：成功后返回生效组，未配置网关时不请求', async () => {
    const calls: { url: string; body: unknown }[] = [];
    const fakeFetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      calls.push({ url: String(input), body: JSON.parse(String(init?.body ?? '{}')) });
      return new Response(JSON.stringify({ canaryGroup: 'canary_b.2' }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    }) as typeof fetch;
    const group = await syncCanaryGroupFromLogin('ticket-2', 'h5-ddz-0.1', {
      baseUrl: 'http://gw.example',
      envId: '2',
      clientAssetBuild: 'b-shell-9',
      fetchImpl: fakeFetch,
    });
    expect(group).toBe('canary_b.2');
    expect(getCanaryGroup()).toBe('canary_b.2');
    expect(calls[0]?.body).toEqual({
      loginTicket: 'ticket-2',
      clientVersion: 'h5-ddz-0.1',
      clientAssetBuild: 'b-shell-9',
    });

    const none = await syncCanaryGroupFromLogin('ticket-2', 'h5-ddz-0.1');
    expect(none).toBeNull();
  });

  it('currentClientAssetBuild：读取外壳热更指针，缺失时返回空串（服务端 fail-closed）', () => {
    const previous = (globalThis as { localStorage?: Storage }).localStorage;
    const store = new Map<string, string>();
    (globalThis as { localStorage?: unknown }).localStorage = {
      getItem: (key: string) => store.get(key) ?? null,
      setItem: (key: string, value: string) => { store.set(key, value); },
      removeItem: (key: string) => { store.delete(key); },
      clear: () => { store.clear(); },
      key: (index: number) => [...store.keys()][index] ?? null,
      get length() { return store.size; },
    };
    try {
      expect(currentClientAssetBuild()).toBe('');
      store.set('h5.shell.buildId', 'b-shell-2026-12-22-8f3a2c');
      expect(currentClientAssetBuild()).toBe('b-shell-2026-12-22-8f3a2c');
    } finally {
      if (previous === undefined) {
        delete (globalThis as { localStorage?: unknown }).localStorage;
      } else {
        (globalThis as { localStorage?: unknown }).localStorage = previous;
      }
    }
  });

  it('非法组名回 default；rememberCanaryGroup 统一规范化', () => {
    rememberCanaryGroup('canary_a.1');
    expect(getCanaryGroup()).toBe('canary_a.1');
    expect(applyZonesCanaryGroup({ canaryGroup: '../etc' })).toBe('default');
    expect(getCanaryGroup()).toBe('default');
  });
});
