/**
 * 灰度解析链：决定一个 app 这次用哪一份清单地址。
 *
 * <h2>规则（按顺序，先命中先用）</h2>
 * <ol>
 *   <li>显式 {@code assetGroup} 覆盖（实验 / 定向验证）；</li>
 *   <li>账号灰度组 {@code canaryGroup}（登录网关 {@code /login/{envId}/zones} 回显）——默认路径；</li>
 *   <li>{@code default}。</li>
 * </ol>
 *
 * <p>默认行为因此与未启用灰度时完全一致：没有覆盖、没有灰度组就是 default。
 * 组名只影响清单地址，不影响资源文件本身（资源按内容寻址）。
 */
/** 默认组名（与登录网关 / 风控快照的 default 一致）。 */
export const DEFAULT_GROUP = 'default';

/** 组名合法性：与 GM / 风控侧一致，避免拼出穿越目录的路径。 */
const GROUP_PATTERN = /^[A-Za-z0-9_.-]{1,32}$/;

/** 解析输入：都可以缺省。 */
export interface GroupInputs {
  /** 显式覆盖（localStorage 或服务端下发）。 */
  assetGroup?: string | null;
  /** 账号灰度组（登录网关回显）。 */
  canaryGroup?: string | null;
}

/** 规范化组名：空 / 不合法一律回 default。 */
export function normalizeGroup(group: string | null | undefined): string {
  const trimmed = group?.trim() ?? '';
  if (trimmed === '' || !GROUP_PATTERN.test(trimmed)) {
    return DEFAULT_GROUP;
  }
  return trimmed;
}

/** 按解析链求生效组。 */
export function resolveGroup(inputs: GroupInputs): string {
  if (inputs.assetGroup !== undefined && inputs.assetGroup !== null && inputs.assetGroup.trim() !== '') {
    return normalizeGroup(inputs.assetGroup);
  }
  return normalizeGroup(inputs.canaryGroup);
}

/**
 * 清单地址。
 *
 * @param baseUrl  资源根（可配置，默认 {@code /h5/}；以后切 CDN 只改这里）
 * @param appId    应用 id
 * @param group    生效组
 */
export function manifestUrl(baseUrl: string, appId: string, group: string): string {
  const base = baseUrl.endsWith('/') ? baseUrl : `${baseUrl}/`;
  return `${base}apps/${appId}/g/${normalizeGroup(group)}/manifest.json`;
}

/** 外壳清单地址（无组维度：外壳常驻，按 buildId 内容寻址）。 */
export function shellManifestUrl(baseUrl: string): string {
  const base = baseUrl.endsWith('/') ? baseUrl : `${baseUrl}/`;
  return `${base}manifest.json`;
}

/** 资源文件的绝对地址：{@code baseUrl + buildRoot + path}。 */
export function fileUrl(baseUrl: string, buildRoot: string, path: string): string {
  const base = baseUrl.endsWith('/') ? baseUrl : `${baseUrl}/`;
  const root = buildRoot.endsWith('/') ? buildRoot : `${buildRoot}/`;
  return `${base}${root}${path}`;
}
