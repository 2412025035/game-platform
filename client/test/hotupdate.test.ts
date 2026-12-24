import { createHash } from 'node:crypto';

import { describe, expect, it } from 'vitest';

import { logicalMapOf, resolveAsset } from '../src/hotupdate/assets';
import { DEFAULT_GROUP, manifestUrl, normalizeGroup, resolveGroup, shellManifestUrl } from '../src/hotupdate/groups';
import { parseIntegrity, verifyIntegrity } from '../src/hotupdate/integrity';
import {
  memoryAssets,
  memoryPointer,
  updateApp,
  updateShell,
  type LoaderEnv,
} from '../src/hotupdate/loader';
import { parseAppManifest, parseShellManifest, shellSatisfies } from '../src/hotupdate/manifest';

function sri(bytes: Buffer): string {
  return `sha256-${createHash('sha256').update(bytes).digest('base64')}`;
}

/** 假 fetch：按 URL 返回预置内容，记录请求次数。 */
function fakeFetch(routes: Record<string, { body: Buffer | string; status?: number }>) {
  const calls: string[] = [];
  const impl = (async (input: RequestInfo | URL) => {
    const url = String(input);
    calls.push(url);
    const route = routes[url];
    if (route === undefined) {
      return new Response('not found', { status: 404 });
    }
    if (route.status !== undefined && route.status !== 200) {
      return new Response(String(route.body), { status: route.status });
    }
    return new Response(typeof route.body === 'string' ? route.body : new Uint8Array(route.body));
  }) as typeof fetch;
  return { impl, calls };
}

const JS = Buffer.from('console.log("shell");');
const PNG = Buffer.from('fake-png-bytes');

describe('groups：灰度解析链（默认 A，可覆盖 C）', () => {
  it('无输入时是 default', () => {
    expect(resolveGroup({})).toBe(DEFAULT_GROUP);
  });

  it('默认跟随账号灰度组', () => {
    expect(resolveGroup({ canaryGroup: 'canary-a' })).toBe('canary-a');
  });

  it('显式覆盖优先于灰度组', () => {
    expect(resolveGroup({ assetGroup: 'exp-1', canaryGroup: 'canary-a' })).toBe('exp-1');
  });

  it('非法 / 空白组名回 default（防目录穿越）', () => {
    expect(normalizeGroup('../etc')).toBe(DEFAULT_GROUP);
    expect(normalizeGroup('  ')).toBe(DEFAULT_GROUP);
    expect(normalizeGroup('canary_a.1')).toBe('canary_a.1');
  });

  it('清单地址按组拼接，baseUrl 结尾斜杠可有可无', () => {
    expect(manifestUrl('/h5', 'doudizhu', 'canary-a')).toBe('/h5/apps/doudizhu/g/canary-a/manifest.json');
    expect(manifestUrl('/h5/', 'doudizhu', 'canary-a')).toBe('/h5/apps/doudizhu/g/canary-a/manifest.json');
    expect(shellManifestUrl('/h5/')).toBe('/h5/manifest.json');
  });
});

describe('manifest：解析与校验', () => {
  const shell = { schema: 2, shellBuildId: 'b-shell-1', apps: ['doudizhu'], files: [{ path: 'index.html', integrity: sri(JS) }] };

  it('合法外壳清单可解析', () => {
    expect(parseShellManifest(shell).shellBuildId).toBe('b-shell-1');
  });

  it('schema 不兼容直接报错', () => {
    expect(() => parseShellManifest({ ...shell, schema: 1 })).toThrow(/schema/);
  });

  it('files 为空、路径绝对或含 .. 都报错', () => {
    expect(() => parseShellManifest({ ...shell, files: [] })).toThrow(/files/);
    expect(() => parseShellManifest({ ...shell, files: [{ path: '/etc/passwd', integrity: sri(JS) }] })).toThrow(/相对路径/);
    expect(() => parseShellManifest({ ...shell, files: [{ path: '../x.js', integrity: sri(JS) }] })).toThrow(/相对路径/);
  });

  it('integrity 必须是 sha256-<base64>', () => {
    expect(() => parseShellManifest({ ...shell, files: [{ path: 'a.js', integrity: 'md5-xx' }] })).toThrow(/integrity/);
  });

  it('应用清单带 logical 与 minShell', () => {
    const app = parseAppManifest({
      schema: 2,
      appId: 'doudizhu',
      buildId: 'b-ddz-1',
      group: 'default',
      minShell: 'b-shell-1',
      files: [{ path: 'assets/bg.png', logical: 'table/bg', integrity: sri(PNG), size: PNG.length }],
    });
    expect(app.minShell).toBe('b-shell-1');
    expect(app.files[0]?.logical).toBe('table/bg');
  });

  it('minShell 比较：缺省满足，旧外壳不满足', () => {
    expect(shellSatisfies('b-shell-1', undefined)).toBe(true);
    expect(shellSatisfies('b-shell-2026-12-22-a', 'b-shell-2026-12-22-a')).toBe(true);
    expect(shellSatisfies('b-shell-2026-12-21-a', 'b-shell-2026-12-22-a')).toBe(false);
  });
});

describe('integrity：完整性校验', () => {
  it('匹配的字节通过，篡改的字节失败', async () => {
    const integrity = sri(PNG);
    expect(await verifyIntegrity(PNG.buffer.slice(PNG.byteOffset, PNG.byteOffset + PNG.byteLength), integrity)).toBe(true);
    const bad = Buffer.from('tampered');
    expect(await verifyIntegrity(bad.buffer.slice(bad.byteOffset, bad.byteOffset + bad.byteLength), integrity)).toBe(false);
  });

  it('不支持的算法报错', () => {
    expect(() => parseIntegrity('md5-abc')).toThrow(/不支持/);
  });
});

describe('loader：更新事务（原子切换 / 一致不下载 / 失败保留旧版）', () => {
  function env(routes: Record<string, { body: Buffer | string; status?: number }>): LoaderEnv & { calls: string[] } {
    const { impl, calls } = fakeFetch(routes);
    return { baseUrl: '/h5/', fetchImpl: impl, pointer: memoryPointer(), cache: memoryAssets(), calls };
  }

  const shellManifest = {
    schema: 2,
    shellBuildId: 'b-shell-1',
    apps: ['doudizhu'],
    files: [{ path: 'index.html', integrity: sri(JS) }],
  };

  it('首次更新：下载并写入指针', async () => {
    const e = env({
      '/h5/manifest.json': { body: JSON.stringify(shellManifest) },
      '/h5/builds/b-shell-1/index.html': { body: JS },
    });
    const result = await updateShell(e);
    expect(result.updated).toBe(true);
    expect(result.buildId).toBe('b-shell-1');
    expect(e.pointer?.get('h5.shell.buildId')).toBe('b-shell-1');
  });

  it('版本一致时不下载任何文件（一致是常态）', async () => {
    const e = env({
      '/h5/manifest.json': { body: JSON.stringify(shellManifest) },
      '/h5/builds/b-shell-1/index.html': { body: JS },
    });
    await updateShell(e);
    const before = e.calls.length;
    const again = await updateShell(e);
    expect(again.updated).toBe(false);
    expect(e.calls.length).toBe(before + 1); // 只多了一次清单请求
  });

  it('下载失败：不切换指针，旧版本仍可用', async () => {
    const e = env({ '/h5/manifest.json': { body: JSON.stringify({ ...shellManifest, shellBuildId: 'b-shell-2' }) } });
    await expect(updateShell(e)).rejects.toThrow(/404/);
    expect(e.pointer?.get('h5.shell.buildId')).toBeNull();
  });

  it('哈希不匹配：不切换指针', async () => {
    const e = env({
      '/h5/manifest.json': { body: JSON.stringify(shellManifest) },
      '/h5/builds/b-shell-1/index.html': { body: 'tampered' },
    });
    await expect(updateShell(e)).rejects.toThrow(/完整性/);
    expect(e.pointer?.get('h5.shell.buildId')).toBeNull();
  });

  it('外壳过旧：拒绝下载 app 并提示刷新', async () => {
    const appManifest = {
      schema: 2,
      appId: 'doudizhu',
      buildId: 'b-ddz-1',
      group: 'default',
      minShell: 'b-shell-9',
      files: [{ path: 'a.js', integrity: sri(JS) }],
    };
    const e = env({ '/h5/apps/doudizhu/g/default/manifest.json': { body: JSON.stringify(appManifest) } });
    await expect(updateApp('doudizhu', 'default', e)).rejects.toThrow(/外壳版本过低/);
  });

  it('app 更新后逻辑名可解析到真实地址', async () => {
    const appManifest = {
      schema: 2,
      appId: 'doudizhu',
      buildId: 'b-ddz-1',
      group: 'default',
      files: [{ path: 'assets/bg.png', logical: 'table/bg', integrity: sri(PNG) }],
    };
    const e = env({
      '/h5/apps/doudizhu/g/default/manifest.json': { body: JSON.stringify(appManifest) },
      '/h5/apps/doudizhu/builds/b-ddz-1/assets/bg.png': { body: PNG },
    });
    await updateApp('doudizhu', 'default', e);
    const map = logicalMapOf(parseAppManifest(appManifest));
    expect(resolveAsset(map, 'table/bg', '/h5/', 'apps/doudizhu/builds/b-ddz-1')).toBe(
      '/h5/apps/doudizhu/builds/b-ddz-1/assets/bg.png',
    );
    expect(() => resolveAsset(map, 'table/missing', '/h5/', 'x')).toThrow(/未知资源/);
  });
});
