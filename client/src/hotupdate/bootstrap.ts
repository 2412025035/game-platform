/**
 * 启动引导：在挂载 Vue 之前检查一次资源更新（可选）。
 *
 * <h2>为什么默认关闭</h2>
 * 开发与联调阶段资源根（{@code /h5/}）并不存在，无条件请求只会制造 404 噪音。
 * 只有部署时配置了 {@code VITE_ASSET_BASE_URL} 才启用；启用后更新失败也不阻塞启动，
 * 因为旧版本资源仍在本地缓存里可用。
 *
 * <h2>为什么这里不刷新页面</h2>
 * 更新是「下载并切换指针」，真正生效在下次进入；在房间里时更不能刷新。
 * 是否提示、何时刷新由界面决定，这里只负责把结果记到会话状态里。
 *
 * <h2>启动崩溃保护先于更新检查</h2>
 * 上一次启动如果连续失败，必须先回退指针再检查更新，否则会立刻又切回坏版本。
 * 回退后记录被清除，健康启动时再清一次（幂等）。
 */
import { recoverIfCrashed, beginBoot, markBootHealthy } from './bootGuard';
import { resolveGroup } from './groups';
import { SHELL_POINTER_KEY, appPointerKey, appPreviousKey, localStoragePointer } from './loader';
import { checkForUpdates, type CheckOutcome } from './runtime';
import { getAssetGroupOverride, getCanaryGroup, setCanaryGroup } from './prefs';
import { METRIC_NAMES, inc, snapshot } from './metrics';

/** 外壳上一个版本的指针键（与 loader 内部约定一致）。 */
const SHELL_PREVIOUS = 'h5.shell.previous';

/** 资源根；未配置则不启用热更。 */
export function assetBaseUrl(): string | null {
  const value = import.meta.env.VITE_ASSET_BASE_URL;
  return typeof value === 'string' && value.trim() !== '' ? value.trim() : null;
}

/** 某个 app 这次使用哪个组（覆盖 > 灰度组 > default）。 */
export function groupForApp(appId: string): string {
  return resolveGroup({
    assetGroup: getAssetGroupOverride(appId),
    canaryGroup: getCanaryGroup(),
  });
}

/**
 * 检查并应用更新。
 *
 * @param appIds  当前可进入的应用
 * @param roomId  当前房间号（空串 = 不在房间，可静默更新）
 * @returns 结果；未配置资源根时返回 null
 */
export async function bootstrapUpdates(appIds: readonly string[], roomId: string): Promise<CheckOutcome | null> {
  const baseUrl = assetBaseUrl();
  if (baseUrl === null) {
    return null;
  }
  try {
    const pointer = localStoragePointer();
    const recovered = recoverIfCrashed(pointer);
    if (recovered !== null) {
      console.warn(`上一个版本连续启动失败，已回退：${recovered.key} → ${recovered.rolledBackTo ?? '内置版本'}`);
      inc(METRIC_NAMES.rollbacks);
    }
    // 启动标记：真正挂载成功后由 markHealthy 清除；中途崩溃则下次启动次数 +1。
    const shellBuild = pointer.get(SHELL_POINTER_KEY);
    if (shellBuild !== null) {
      beginBoot(pointer, SHELL_POINTER_KEY, shellBuild, pointer.get(SHELL_PREVIOUS) ?? null);
    }
    for (const appId of appIds) {
      const build = pointer.get(appPointerKey(appId));
      if (build !== null) {
        beginBoot(pointer, appPointerKey(appId), build, pointer.get(appPreviousKey(appId)) ?? null);
      }
    }
    const groups = Object.fromEntries(appIds.map((appId) => [
      appId,
      { assetGroup: getAssetGroupOverride(appId), canaryGroup: getCanaryGroup() },
    ]));
    return await checkForUpdates(appIds, groups, { roomId }, { baseUrl });
  } catch (error) {
    console.warn('资源热更检查失败，继续使用本地版本', error);
    inc(METRIC_NAMES.failures);
    return null;
  }
}

/** 应用挂载成功时调用：清除启动标记（下次启动重新计数）。 */
export function markHealthy(): void {
  if (assetBaseUrl() === null) {
    return;
  }
  markBootHealthy(localStoragePointer());
}

/** 登录网关回显灰度组时调用，下次取清单即按新组。 */
export function rememberCanaryGroup(group: string): void {
  setCanaryGroup(group);
}

/** 指标快照（排查用；部署后可接到服务端上报）。 */
export function updateMetrics(): Record<string, number> {
  return snapshot();
}
