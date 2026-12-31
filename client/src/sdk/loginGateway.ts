/**
 * 登录网关 HTTP 对接（A3）：把 {@code /login/{envId}/zones} 回显的 {@code canaryGroup} 落到本地偏好，
 * 并带上当前外壳 buildId（{@code clientAssetBuild}）供服务端按 {@code MinClientAsset} 硬拦。
 *
 * <h2>为什么在登录成功后调一次 zones</h2>
 * 资源分组默认跟随账号灰度组；但进入登录服之前的 WS 登录回包不带灰度组。
 * 登录网关的区服列表接口会回显本次分流命中的组，把它记下来后，
 * 下一次资源清单解析（启动检查 / 离开房间检查 / 进入游戏）就会按同一组取清单。
 *
 * <p>未配置 {@code VITE_LOGIN_BASE_URL} 时不发请求（本地开发不制造 404 噪音）；
 * 同步失败只告警，沿用本地上次记下的组，不影响登录本身。
 */
import { rememberCanaryGroup } from '../hotupdate/bootstrap';
import { normalizeGroup } from '../hotupdate/groups';
import { SHELL_POINTER_KEY, localStoragePointer } from '../hotupdate/loader';

/** 区服列表响应里用到的字段（其余字段原样返回给调用方）。 */
export interface ZoneDirectoryResponse {
  zones?: unknown[];
  canaryGroup?: string;
  [key: string]: unknown;
}

/** 区服列表请求体（与 loginserver 的 {@code ZoneListRequest} 一致）。 */
export interface ZonesRequest {
  loginTicket: string;
  packageId?: string;
  clientVersion?: string;
  clientAssetBuild?: string;
}

/**
 * 当前客户端外壳 buildId（热更指针 {@code h5.shell.buildId}）。
 *
 * <p>登录网关用它与路由快照的 {@code MinClientAsset} 比较；没有指针（未走引导层）时返回空串，
 * 服务端对非空门槛按 fail-closed 处理。
 */
export function currentClientAssetBuild(): string {
  try {
    return localStoragePointer().get(SHELL_POINTER_KEY) ?? '';
  } catch {
    return '';
  }
}

/** 登录网关根地址（可配置，缺省关闭）。 */
export function loginGatewayBaseUrl(): string | null {
  const value = import.meta.env.VITE_LOGIN_BASE_URL;
  return typeof value === 'string' && value.trim() !== '' ? value.trim().replace(/\/+$/, '') : null;
}

/** 区服列表地址：{@code {base}/login/{envId}/zones}。 */
export function zonesUrl(baseUrl: string, envId: string): string {
  return `${baseUrl.replace(/\/+$/, '')}/login/${encodeURIComponent(envId)}/zones`;
}

/** 把 zones 回显的灰度组规范化并写入本地偏好；返回生效组名。 */
export function applyZonesCanaryGroup(view: unknown): string {
  const raw = view !== null && typeof view === 'object'
    ? (view as Record<string, unknown>).canaryGroup
    : undefined;
  const group = normalizeGroup(typeof raw === 'string' ? raw : null);
  rememberCanaryGroup(group);
  return group;
}

/** 拉取区服列表并把回显的灰度组写入本地偏好。 */
export async function fetchZones(
  envId: string,
  request: ZonesRequest,
  options: { baseUrl?: string; fetchImpl?: typeof fetch } = {},
): Promise<ZoneDirectoryResponse> {
  const baseUrl = options.baseUrl ?? loginGatewayBaseUrl();
  if (baseUrl === null) {
    throw new Error('未配置登录网关地址（VITE_LOGIN_BASE_URL）');
  }
  const fetchImpl = options.fetchImpl ?? fetch;
  const response = await fetchImpl(zonesUrl(baseUrl, envId), {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(request),
    cache: 'no-store',
  });
  if (!response.ok) {
    throw new Error(`登录网关区服列表失败 ${response.status}`);
  }
  const view = (await response.json()) as ZoneDirectoryResponse;
  applyZonesCanaryGroup(view);
  return view;
}

/**
 * 登录成功后同步灰度组（后台、不阻塞、不抛出）。
 *
 * @returns 同步到的生效组；未配置网关或同步失败返回 null
 */
export async function syncCanaryGroupFromLogin(
  loginTicket: string,
  clientVersion: string,
  options: {
    envId?: string;
    baseUrl?: string;
    packageId?: string;
    clientAssetBuild?: string;
    fetchImpl?: typeof fetch;
  } = {},
): Promise<string | null> {
  const baseUrl = options.baseUrl ?? loginGatewayBaseUrl();
  if (baseUrl === null) {
    return null;
  }
  const envId = options.envId ?? (import.meta.env.VITE_LOGIN_ENV_ID || '1');
  try {
    const request: ZonesRequest = {
      loginTicket,
      clientVersion,
      clientAssetBuild: options.clientAssetBuild ?? currentClientAssetBuild(),
    };
    if (options.packageId !== undefined) {
      request.packageId = options.packageId;
    }
    const fetchOptions: { baseUrl?: string; fetchImpl?: typeof fetch } = { baseUrl };
    if (options.fetchImpl !== undefined) {
      fetchOptions.fetchImpl = options.fetchImpl;
    }
    const view = await fetchZones(envId, request, fetchOptions);
    return applyZonesCanaryGroup(view);
  } catch (error) {
    console.warn('登录网关灰度组同步失败，沿用本地组', error);
    return null;
  }
}
