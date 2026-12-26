/**
 * 完整性校验与本地缓存（Cache Storage 优先）。
 *
 * <h2>为什么按 buildId 分桶</h2>
 * 一个 buildId 对应一份完整的资源集合。分桶让「切换」只是换一个桶名，
 * 天然满足原子性：新桶没写完整就永远不切过去，旧桶还在，随时可回退。
 *
 * <h2>为什么缓存的是响应而不是文件</h2>
 * 浏览器只会从 Cache Storage 里按 Request 命中；把每个资源作为一条 Response 存进去，
 * 后续加载可直接 {@code caches.match}，不需要再走一遍 IndexedDB 序列化。
 *
 * <h2>超时与有限重试（A2 / D6）</h2>
 * 挂起的请求会拖住启动与下载：每个请求都带超时（默认 2 秒），
 * 网络错误、5xx、半包 / 哈希不匹配有限次指数退避重试（默认 2 次）；4xx 不重试。
 */

/** 默认单次请求超时（毫秒）。 */
export const DEFAULT_TIMEOUT_MS = 2000;

/** 默认重试次数（不含首次）。 */
export const DEFAULT_RETRIES = 2;

/** 默认退避基数（毫秒）：第 n 次重试等待 base * 2^(n-1)。 */
export const DEFAULT_RETRY_DELAY_MS = 100;

/** 一个 build 的缓存桶名。 */
export function cacheName(buildId: string): string {
  return `h5-${buildId}`;
}

/** 可注入的请求策略（单测把 sleep 置空即可瞬时跑完重试）。 */
export interface FetchPolicy {
  timeoutMs?: number;
  retries?: number;
  retryDelayMs?: number;
  sleep?: (ms: number) => Promise<void>;
}

const defaultSleep = (ms: number): Promise<void> =>
  new Promise((resolve) => {
    setTimeout(resolve, ms);
  });

/** 生成单次请求的超时信号；{@code ms <= 0} 表示不设超时。 */
export function timeoutSignal(ms: number): AbortSignal | undefined {
  if (ms <= 0) {
    return undefined;
  }
  if (typeof AbortSignal !== 'undefined' && typeof AbortSignal.timeout === 'function') {
    return AbortSignal.timeout(ms);
  }
  const controller = new AbortController();
  setTimeout(() => controller.abort(), ms);
  return controller.signal;
}

/** 可重试的 HTTP 状态：服务端暂时不可用 / 限流；4xx（除 408/429）不重试。 */
export function isRetryableStatus(status: number): boolean {
  return status >= 500 || status === 408 || status === 429;
}

/** 带状态码的下载错误：{@link retryable} 决定是否值得重试。 */
export class FetchStatusError extends Error {
  readonly status: number;
  readonly retryable: boolean;

  constructor(status: number, url: string) {
    super(`下载失败 ${status}：${url}`);
    this.name = 'FetchStatusError';
    this.status = status;
    this.retryable = isRetryableStatus(status);
  }
}

/**
 * 单次请求（带超时）；非 2xx 抛 {@link FetchStatusError}。
 */
export async function fetchWithTimeout(
  url: string,
  fetchImpl: typeof fetch = fetch,
  timeoutMs: number = DEFAULT_TIMEOUT_MS,
): Promise<Response> {
  const init: RequestInit = { cache: 'no-cache' };
  const signal = timeoutSignal(timeoutMs);
  if (signal !== undefined) {
    init.signal = signal;
  }
  const response = await fetchImpl(url, init);
  if (!response.ok) {
    throw new FetchStatusError(response.status, url);
  }
  return response;
}

/**
 * 拉取文本/JSON 类小资源的重试包装：网络错误与可重试状态按指数退避重试。
 */
export async function fetchWithRetry(
  url: string,
  fetchImpl: typeof fetch = fetch,
  policy: FetchPolicy = {},
): Promise<Response> {
  const retries = Math.max(0, policy.retries ?? DEFAULT_RETRIES);
  const timeoutMs = policy.timeoutMs ?? DEFAULT_TIMEOUT_MS;
  const retryDelayMs = policy.retryDelayMs ?? DEFAULT_RETRY_DELAY_MS;
  const sleep = policy.sleep ?? defaultSleep;
  let lastError: unknown;
  for (let attempt = 0; attempt <= retries; attempt++) {
    try {
      return await fetchWithTimeout(url, fetchImpl, timeoutMs);
    } catch (error) {
      lastError = error;
      const nonRetryable = error instanceof FetchStatusError && !error.retryable;
      if (nonRetryable || attempt === retries) {
        throw error;
      }
      await sleep(retryDelayMs * 2 ** attempt);
    }
  }
  throw lastError instanceof Error ? lastError : new Error(String(lastError));
}

/** 把 SRI（{@code sha256-<base64>}）转成 WebCrypto 需要的参数。 */
export function parseIntegrity(integrity: string): { algorithm: 'SHA-256'; expected: Uint8Array } {
  const match = /^sha256-([A-Za-z0-9+/=]+)$/.exec(integrity);
  if (match === null || match[1] === undefined) {
    throw new Error(`不支持的 integrity：${integrity}`);
  }
  const binary = atob(match[1]);
  const expected = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    expected[i] = binary.charCodeAt(i);
  }
  return { algorithm: 'SHA-256', expected };
}

/** 计算 SHA-256，返回原始字节。 */
export async function sha256(bytes: ArrayBuffer): Promise<Uint8Array> {
  return new Uint8Array(await crypto.subtle.digest('SHA-256', bytes));
}

/** 定长比较（不因第一个不同字节提前返回，避免把比较过程暴露成时序）。 */
export function bytesEqual(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= (a[i] ?? 0) ^ (b[i] ?? 0);
  }
  return diff === 0;
}

/**
 * 校验一段字节是否匹配 integrity。
 *
 * @param bytes 下载到的内容
 * @param integrity 清单里的 SRI
 */
export async function verifyIntegrity(bytes: ArrayBuffer, integrity: string): Promise<boolean> {
  const { expected } = parseIntegrity(integrity);
  return bytesEqual(await sha256(bytes), expected);
}

/**
 * 下载 + 校验一个资源；损坏 / 半包时有限次重试，仍失败则抛错
 * （由调用方决定放弃本次更新、保留旧版本）。
 *
 * @param url       资源绝对地址
 * @param integrity 清单里的 SRI
 * @param fetchImpl 可注入（单测用假实现）
 * @param policy    超时与重试策略
 */
export async function fetchVerified(
  url: string,
  integrity: string,
  fetchImpl: typeof fetch = fetch,
  policy: FetchPolicy = {},
): Promise<ArrayBuffer> {
  const retries = Math.max(0, policy.retries ?? DEFAULT_RETRIES);
  const timeoutMs = policy.timeoutMs ?? DEFAULT_TIMEOUT_MS;
  const retryDelayMs = policy.retryDelayMs ?? DEFAULT_RETRY_DELAY_MS;
  const sleep = policy.sleep ?? defaultSleep;
  let lastError: unknown;
  for (let attempt = 0; attempt <= retries; attempt++) {
    try {
      const response = await fetchWithTimeout(url, fetchImpl, timeoutMs);
      const bytes = await response.arrayBuffer();
      if (!(await verifyIntegrity(bytes, integrity))) {
        throw new Error(`完整性校验失败：${url}`);
      }
      return bytes;
    } catch (error) {
      lastError = error;
      const nonRetryable = error instanceof FetchStatusError && !error.retryable;
      if (nonRetryable || attempt === retries) {
        throw error;
      }
      await sleep(retryDelayMs * 2 ** attempt);
    }
  }
  throw lastError instanceof Error ? lastError : new Error(String(lastError));
}
