/**
 * 本地偏好：账号灰度组与手动覆盖组。
 *
 * <h2>为什么存在本地而不是每次问服务端</h2>
 * 资源加载可能早于登录（首屏），此时还没有 {@code canaryGroup}。
 * 把上一次登录回显的组记下来，首屏即可按同一组取清单；登录拿到新值后再覆盖。
 *
 * <p>覆盖组（{@code assetGroup}）只给实验/定向验证用，默认不设置。
 */
import { DEFAULT_GROUP, normalizeGroup } from './groups';

const CANARY_KEY = 'h5.canaryGroup';

/** 覆盖组的键按 app 区分：不同游戏可以各自灰度。 */
function assetGroupKey(appId: string): string {
  return `h5.assetGroup.${appId}`;
}

/** 无 localStorage 环境（单测 / 隐私模式被禁用）下的内存兜底。 */
const fallbackStorage: Storage = (() => {
  const values = new Map<string, string>();
  return {
    get length() {
      return values.size;
    },
    clear: () => values.clear(),
    getItem: (key) => values.get(key) ?? null,
    key: (index) => [...values.keys()][index] ?? null,
    removeItem: (key) => void values.delete(key),
    setItem: (key, value) => void values.set(key, value),
  };
})();

function defaultStorage(): Storage {
  return typeof localStorage !== 'undefined' ? localStorage : fallbackStorage;
}

/** 读上次的账号灰度组（没有则 default）。 */
export function getCanaryGroup(storage: Storage = defaultStorage()): string {
  return normalizeGroup(storage.getItem(CANARY_KEY));
}

/** 记下登录网关回显的灰度组；default 不写入（保持「没有记录」的语义）。 */
export function setCanaryGroup(group: string, storage: Storage = defaultStorage()): void {
  const normalized = normalizeGroup(group);
  if (normalized === DEFAULT_GROUP) {
    storage.removeItem(CANARY_KEY);
    return;
  }
  storage.setItem(CANARY_KEY, normalized);
}

/** 读某个 app 的手动覆盖组（没有则 null）。 */
export function getAssetGroupOverride(appId: string, storage: Storage = defaultStorage()): string | null {
  return storage.getItem(assetGroupKey(appId));
}

/** 设置/清除覆盖组（传 null 清除）。 */
export function setAssetGroupOverride(appId: string, group: string | null, storage: Storage = defaultStorage()): void {
  if (group === null || group.trim() === '') {
    storage.removeItem(assetGroupKey(appId));
    return;
  }
  storage.setItem(assetGroupKey(appId), normalizeGroup(group));
}
