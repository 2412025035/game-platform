import { beforeEach, describe, expect, it } from 'vitest';

import { getAssetGroupOverride, setAssetGroupOverride, setCanaryGroup } from '../src/hotupdate/prefs';
import { memoryPointer, SHELL_POINTER_KEY, appPointerKey } from '../src/hotupdate/loader';
import { METRIC_NAMES, inc, reset as resetMetrics, snapshot } from '../src/hotupdate/metrics';
import {
  buildMetricsPayload,
  metricsReportUrl,
  reportClientMetrics,
  resetMetricsReporter,
  type MetricsReportPayload,
} from '../src/hotupdate/metricsReporter';
import { clearAuthTicket, getAuthTicket, setAuthTicket } from '../src/sdk/authTicket';

describe('S1：客户端指标上报（metricsReporter）', () => {
  beforeEach(() => {
    resetMetrics();
    resetMetricsReporter();
    clearAuthTicket();
    setCanaryGroup('default');
    setAssetGroupOverride('doudizhu', null);
  });

  it('载荷只含组名、buildId、计数器与场景，不含 PII', () => {
    setCanaryGroup('canary-a');
    const pointer = memoryPointer();
    pointer.set(SHELL_POINTER_KEY, 'b-shell-1');
    pointer.set(appPointerKey('doudizhu'), 'b-ddz-2');
    inc(METRIC_NAMES.failures, 2);
    inc(METRIC_NAMES.rollbacks);
    setAuthTicket('ticket-secret');

    const payload = buildMetricsPayload('failure', ['doudizhu'], pointer);
    expect(payload).toEqual({
      canaryGroup: 'canary-a',
      assetGroup: 'canary-a',
      shellBuildId: 'b-shell-1',
      appBuildIds: { doudizhu: 'b-ddz-2' },
      counters: snapshot(),
      scenario: 'failure',
    });
    expect(payload.counters).toMatchObject({
      [METRIC_NAMES.failures]: 2,
      [METRIC_NAMES.rollbacks]: 1,
    });
    const keys = Object.keys(payload).sort();
    expect(keys).toEqual(['appBuildIds', 'assetGroup', 'canaryGroup', 'counters', 'scenario', 'shellBuildId']);
    expect(JSON.stringify(payload)).not.toContain('ticket-secret');
    expect(getAuthTicket()).toBe('ticket-secret');
  });

  it('生效组优先取 assetGroup 覆盖，其次 canaryGroup', () => {
    setCanaryGroup('canary-a');
    setAssetGroupOverride('doudizhu', 'exp-1');
    const pointer = memoryPointer();
    expect(buildMetricsPayload('healthy', ['doudizhu'], pointer).assetGroup).toBe('exp-1');
    setAssetGroupOverride('doudizhu', null);
    expect(getAssetGroupOverride('doudizhu')).toBeNull();
    expect(buildMetricsPayload('healthy', ['doudizhu'], pointer).assetGroup).toBe('canary-a');
  });

  it('上报地址按 baseUrl 与 envId 拼接', () => {
    expect(metricsReportUrl('http://gw.example/', '2')).toBe('http://gw.example/h5/metrics/client?envId=2');
  });

  it('有地址与票据时 POST JSON，票据只放 Authorization 头', async () => {
    setCanaryGroup('canary-a');
    inc(METRIC_NAMES.failures);
    const pointer = memoryPointer();
    pointer.set(SHELL_POINTER_KEY, 'b-shell-1');
    pointer.set(appPointerKey('doudizhu'), 'b-ddz-1');
    const calls: { url: string; init: RequestInit }[] = [];
    const fakeFetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      calls.push({ url: String(input), init: init ?? {} });
      return new Response(JSON.stringify({ accepted: true }), { status: 202 });
    }) as typeof fetch;

    const ok = await reportClientMetrics('healthy', {
      baseUrl: 'http://gw.example/',
      envId: '2',
      ticket: 'ticket-1',
      fetchImpl: fakeFetch,
      pointer,
      now: () => 1_000,
    });

    expect(ok).toBe(true);
    expect(calls).toHaveLength(1);
    expect(calls[0]?.url).toBe('http://gw.example/h5/metrics/client?envId=2');
    expect(calls[0]?.init.method).toBe('POST');
    const headers = calls[0]?.init.headers as Record<string, string>;
    expect(headers.Authorization).toBe('Bearer ticket-1');
    expect(headers['Content-Type']).toBe('application/json');
    const bodyText = String(calls[0]?.init.body ?? '');
    expect(bodyText).not.toContain('ticket-1');
    const body = JSON.parse(bodyText) as MetricsReportPayload;
    expect(body).toEqual({
      canaryGroup: 'canary-a',
      assetGroup: 'canary-a',
      shellBuildId: 'b-shell-1',
      appBuildIds: { doudizhu: 'b-ddz-1' },
      counters: { [METRIC_NAMES.failures]: 1 },
      scenario: 'healthy',
    });
  });

  it('未配置地址或没有票据时跳过网络请求（不制造噪音）', async () => {
    let called = 0;
    const fakeFetch = (async () => {
      called += 1;
      return new Response('{}', { status: 202 });
    }) as typeof fetch;

    expect(await reportClientMetrics('healthy', { baseUrl: null, ticket: 't', fetchImpl: fakeFetch })).toBe(false);
    expect(await reportClientMetrics('healthy', { baseUrl: 'http://gw.example', ticket: null, fetchImpl: fakeFetch }))
      .toBe(false);
    expect(called).toBe(0);
  });

  it('失败后指数退避，且会话内最多上报 N 次', async () => {
    let now = 10_000;
    let calls = 0;
    const fakeFetch = (async () => {
      calls += 1;
      return new Response('boom', { status: 500 });
    }) as typeof fetch;
    const options = {
      baseUrl: 'http://gw.example',
      ticket: 'ticket-1',
      fetchImpl: fakeFetch,
      pointer: memoryPointer(),
      now: () => now,
      maxReports: 3,
      retryBaseMs: 1_000,
      maxRetryDelayMs: 10_000,
    };

    // 第 1 次失败：退避 baseDelay=1000
    expect(await reportClientMetrics('failure', options)).toBe(false);
    expect(calls).toBe(1);
    // 退避期内直接跳过，不发请求
    expect(await reportClientMetrics('failure', options)).toBe(false);
    expect(calls).toBe(1);
    // 过了退避期再试，仍失败（退避 2000）
    now += 1_000;
    expect(await reportClientMetrics('failure', options)).toBe(false);
    expect(calls).toBe(2);
    now += 1_999;
    expect(await reportClientMetrics('failure', options)).toBe(false);
    expect(calls).toBe(2);
    // 第 3 次尝试（达到会话上限）
    now += 1;
    expect(await reportClientMetrics('failure', options)).toBe(false);
    expect(calls).toBe(3);
    // 即使过了很久，超过 maxReports 后不再重试（不形成重试风暴）
    now += 60_000;
    expect(await reportClientMetrics('failure', options)).toBe(false);
    expect(calls).toBe(3);
  });

  it('失败后成功会清空退避与失败计数', async () => {
    let now = 1_000;
    let calls = 0;
    let fail = true;
    const fakeFetch = (async () => {
      calls += 1;
      if (fail) {
        throw new Error('network down');
      }
      return new Response('{"accepted":true}', { status: 202 });
    }) as typeof fetch;
    const options = {
      baseUrl: 'http://gw.example',
      ticket: 'ticket-1',
      fetchImpl: fakeFetch,
      pointer: memoryPointer(),
      now: () => now,
      retryBaseMs: 500,
    };
    expect(await reportClientMetrics('failure', options)).toBe(false);
    fail = false;
    now += 500;
    expect(await reportClientMetrics('healthy', options)).toBe(true);
    // 成功后无退避：下一次立即可以上报
    expect(await reportClientMetrics('healthy', options)).toBe(true);
    expect(calls).toBe(3);
  });

  it('登录票据存在内存单例里，可用于上报（不落盘）', () => {
    setAuthTicket('ticket-a');
    expect(getAuthTicket()).toBe('ticket-a');
    setAuthTicket('  ');
    expect(getAuthTicket()).toBeNull();
    setAuthTicket('ticket-b');
    clearAuthTicket();
    expect(getAuthTicket()).toBeNull();
  });
});
