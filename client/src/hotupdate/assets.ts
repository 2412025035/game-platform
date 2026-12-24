/**
 * B 类资源（纹理/音频/字体等）的逻辑名解析。
 *
 * <h2>为什么代码里不写哈希文件名</h2>
 * 构建后文件名带内容哈希（{@code table-bg-1a2b.png}），代码里写死就会「一换资源就得改代码」，
 * 热更也就失去意义。代码只认逻辑名（{@code table/bg}），由当前生效的清单把它映射到真实路径。
 */
import type { AppManifest } from './manifest';

/** 逻辑名 → 真实相对路径。 */
export type LogicalMap = ReadonlyMap<string, string>;

/** 从清单里挑出带 logical 的条目，建立映射。 */
export function logicalMapOf(manifest: AppManifest): LogicalMap {
  const map = new Map<string, string>();
  for (const file of manifest.files) {
    if (file.logical !== undefined) {
      if (map.has(file.logical)) {
        throw new Error(`逻辑名重复：${file.logical}`);
      }
      map.set(file.logical, file.path);
    }
  }
  return map;
}

/**
 * 解析逻辑名到完整地址。
 *
 * @param map     逻辑名映射
 * @param logical 逻辑名，例如 {@code table/bg}
 * @param baseUrl 资源根
 * @param buildRoot 该 build 的根（{@code apps/<id>/builds/<buildId>}）
 */
export function resolveAsset(map: LogicalMap, logical: string, baseUrl: string, buildRoot: string): string {
  const path = map.get(logical);
  if (path === undefined) {
    throw new Error(`未知资源逻辑名：${logical}`);
  }
  const base = baseUrl.endsWith('/') ? baseUrl : `${baseUrl}/`;
  const root = buildRoot.endsWith('/') ? buildRoot : `${buildRoot}/`;
  return `${base}${root}${path}`;
}
