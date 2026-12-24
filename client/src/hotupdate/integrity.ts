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
 */

/** 一个 build 的缓存桶名。 */
export function cacheName(buildId: string): string {
  return `h5-${buildId}`;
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
 * 下载 + 校验一个资源；损坏时抛错（由调用方决定重试或放弃本次更新）。
 *
 * @param url       资源绝对地址
 * @param integrity 清单里的 SRI
 * @param fetchImpl 可注入（单测用假实现）
 */
export async function fetchVerified(
  url: string,
  integrity: string,
  fetchImpl: typeof fetch = fetch,
): Promise<ArrayBuffer> {
  const response = await fetchImpl(url, { cache: 'no-cache' });
  if (!response.ok) {
    throw new Error(`下载失败 ${response.status}：${url}`);
  }
  const bytes = await response.arrayBuffer();
  if (!(await verifyIntegrity(bytes, integrity))) {
    throw new Error(`完整性校验失败：${url}`);
  }
  return bytes;
}
