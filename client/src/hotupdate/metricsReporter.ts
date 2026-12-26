/**
 * 客户端指标上报（S1 §3.2）。
 *
 * <h2>上报什么</h2>
 * 只上报组名、buildId、已登记的计数器与场景名，<b>不传账号 id、token、设备 id</b>；
 * 登录票据只放在 {@code Authorization: Bearer} 头里用于服务端鉴权。
 *
 * <h2>什么时候上报</h2>
 * <ul>
 *   <li>健康启动成功后（有票据时）；</li>
 *   <li>更新检查失败、启动失败回退时立即上报；</li>
 *   <li>登录成功后（拿到票据时）补报一次。</li>
 * </ul>
 *
 * <h2>失败策略</h2>
 * 不阻塞启动/游戏流程、不抛出；失败按指数退避（{@code retryBaseMs * 2^n}，有上限），
 * 且会话内最多上报 {@code maxReports} 次，避免服务端抖动时形成重试风暴。
 */
import { getAuthTicket } from '../sdk/authTicket';
import { normalizeGroup, resolveGroup } from './groups';
import {
  SHELL_POINTER_KEY,
  appPointerKey,
  localStoragePointer,
  memoryPointer,
  type PointerStore,
} from './loader';
import { snapshot } from './metrics';
import { getAssetGroupOverride, getCanaryGroup } from './prefs';

/** 上报载荷（与 loginserver 的 ClientMetricsController 字段一一对应）。 */
export interface MetricsReportPayload {
  canaryGroup: string;
  assetGroup: string;
  shellBuildId: string;
  appBuildIds: Record<string, string>;
  counters: Record<string, number>;
  scenario: string;
}

/** 可注入依赖（单测不需要真网络 / 真存储）。 */
export interface MetricsReporterOptions {
  /** 登录网关根地址；缺省读 VITE_LOGIN_BASE_URL / window.__H5_LOGIN_BASE__。 */
  baseUrl?: string | null;
  /** 环境 id（查询参数 envId）；缺省读 VITE_LOGIN_ENV_ID 或 1。 */
  envId?: string;
  /** 登录票据；缺省读内存里的当前票据。 */
  ticket?: string | null;
  fetchImpl?: typeof fetch;
  pointer?: PointerStore;
  appIds?: readonly string[];
  now?: () => number;
  maxReports?: number;
  retryBaseMs?: number;
  maxRetryDelayMs?: number;
}

const DEFAULT_ENV_ID = '1';
const DEFAULT_APP_IDS = ['doudizhu'] as const;
const DEFAULT_MAX_REPORTS = 6;
const DEFAULT_RETRY_BASE_MS = 1_000;
const DEFAULT_MAX_RETRY_DELAY_MS = 30_000;

/** 会话内的上报状态（尝试次数 + 失败退避）。 */
let attempts = 0;
let consecutiveFailures = 0;
let nextAllowedAt = 0;

/** 清空会话状态（单测用）。 */
export function resetMetricsReporter(): void {
  attempts = 0;
  consecutiveFailures = 0;
  nextAllowedAt = 0;
}

/** 登录网关根地址（未配置返回 null：不制造 404 噪音）。 */
export function metricsReportBaseUrl(): string | null {
  const configured = import.meta.env.VITE_LOGIN_BASE_URL;
  if (typeof configured === 'string' && configured.trim() !== '') {
    return configured.trim().replace(/\/+$/, '');
  }
  if (typeof window !== 'undefined') {
    const injected = (window as unknown as { __H5_LOGIN_BASE__?: unknown }).__H5_LOGIN_BASE__;
    if (typeof injected === 'string' && injected.trim() !== '') {
      return injected.trim().replace(/\/+$/, '');
    }
  }
  return null;
}

/** 上报地址：{@code {base}/h5/metrics/client?envId=...}。 */
export function metricsReportUrl(baseUrl: string, envId: string): string {
  return `${baseUrl.replace(/\/+$/, '')}/h5/metrics/client?envId=${encodeURIComponent(envId)}`;
}

function defaultPointer(): PointerStore {
  try {
    if (typeof localStorage !== 'undefined') {
      return localStoragePointer();
    }
  } catch {
    // 隐私模式 / 非浏览器环境：退回内存空指针
  }
  return memoryPointer();
}

function normalizeScenario(scenario: string): string {
  const trimmed = (scenario ?? '').trim();
  return /^[A-Za-z0-9_.:-]{1,32}$/.test(trimmed) ? trimmed : 'unknown';
}

/** 组装上报载荷（当前组、buildId、计数器快照）。 */
export function buildMetricsPayload(
  scenario: string,
  appIds: readonly string[] = DEFAULT_APP_IDS,
  pointer: PointerStore = defaultPointer(),
): MetricsReportPayload {
  const canaryGroup = normalizeGroup(getCanaryGroup());
  const firstApp = appIds[0] ?? 'doudizhu';
  const assetGroup = resolveGroup({
    assetGroup: getAssetGroupOverride(firstApp),
    canaryGroup,
  });
  const shellBuildId = pointer.get(SHELL_POINTER_KEY) ?? '';
  const appBuildIds: Record<string, string> = {};
  for (const appId of appIds) {
    appBuildIds[appId] = pointer.get(appPointerKey(appId)) ?? '';
  }
  return {
    canaryGroup,
    assetGroup,
    shellBuildId,
    appBuildIds,
    counters: snapshot(),
    scenario: normalizeScenario(scenario),
  };
}

/**
 * 上报一次客户端指标（尽力而为，不抛出）。
 *
 * @returns 服务端确认 2xx 返回 true；未配置地址 / 没有票据 / 被退避或次数上限挡住 / 请求失败返回 false
 */
export async function reportClientMetrics(
  scenario: string,
  options: MetricsReporterOptions = {},
): Promise<boolean> {
  const rawBase = options.baseUrl !== undefined ? options.baseUrl : metricsReportBaseUrl();
  const baseUrl = rawBase === null ? null : rawBase.trim().replace(/\/+$/, '');
  if (baseUrl === null || baseUrl === '') {
    return false;
  }
  const rawTicket = options.ticket !== undefined ? options.ticket : getAuthTicket();
  const ticket = rawTicket === null || rawTicket === undefined ? '' : rawTicket.trim();
  if (ticket === '') {
    return false;
  }
  const now = options.now ?? (() => Date.now());
  const maxReports = options.maxReports ?? DEFAULT_MAX_REPORTS;
  if (attempts >= maxReports) {
    return false;
  }
  const current = now();
  if (current < nextAllowedAt) {
    return false;
  }
  attempts += 1;

  const envId = options.envId ?? (import.meta.env.VITE_LOGIN_ENV_ID || DEFAULT_ENV_ID);
  const appIds = options.appIds ?? DEFAULT_APP_IDS;
  const pointer = options.pointer ?? defaultPointer();
  const payload = buildMetricsPayload(scenario, appIds, pointer);
  const fetchImpl = options.fetchImpl ?? fetch;
  try {
    const response = await fetchImpl(metricsReportUrl(baseUrl, envId), {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${ticket}`,
      },
      body: JSON.stringify(payload),
      cache: 'no-store',
      keepalive: true,
    });
    if (!response.ok) {
      throw new Error(`HTTP ${response.status}`);
    }
    consecutiveFailures = 0;
    nextAllowedAt = 0;
    return true;
  } catch (error) {
    consecutiveFailures += 1;
    const baseDelay = options.retryBaseMs ?? DEFAULT_RETRY_BASE_MS;
    const cap = options.maxRetryDelayMs ?? DEFAULT_MAX_RETRY_DELAY_MS;
    const delay = Math.min(cap, baseDelay * 2 ** (consecutiveFailures - 1));
    nextAllowedAt = now() + delay;
    console.warn('客户端指标上报失败（已退避，不阻塞）', error);
    return false;
  }
}
