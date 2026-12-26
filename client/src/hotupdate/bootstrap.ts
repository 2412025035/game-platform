/**
 * 启动与会话内的资源更新入口。
 *
 * <h2>资源根从哪里来（A0/A2）</h2>
 * 方案 A 下页面由固定引导脚本 {@code boot.js} 先启动：它会把资源根写到
 * {@code window.__H5_ASSET_BASE__} 再加载业务入口，因此部署态不需要再配 {@code VITE_ASSET_BASE_URL}；
 * 开发期既没有引导脚本也没有 {@code /h5/} 目录，两个来源都为空 → 默认关闭，不制造 404 噪音。
 *
 * <h2>启动崩溃保护与更新检查分开</h2>
 * <ul>
 *   <li>{@link beginBootSession}：由 boot 在加载业务入口之前调用（回退坏版本 + 按指针键分桶登记启动）；</li>
 *   <li>{@link bootstrapUpdates}：只负责拉清单 / 下载校验 / 原子切换，可在启动后后台或离开房间时调用；</li>
 *   <li>{@link markHealthy}：业务挂载成功后清除全部启动记录。</li>
 * </ul>
 *
 * <h2>为什么这里不刷新页面</h2>
 * 更新是「下载并切换指针」，真正生效在下次进入；在房间里时更不能刷新。
 * 是否提示、何时刷新由界面决定，这里只负责把结果记到会话状态里。
 */
import { recoverIfCrashed, beginBoot, markBootHealthy, type RecoveredBoot } from './bootGuard';
import { resolveGroup } from './groups';
import {
  SHELL_POINTER_KEY,
  SHELL_PREVIOUS,
  appPointerKey,
  appPreviousKey,
  localStoragePointer,
  type PointerStore,
} from './loader';
import { checkForUpdates, resolveEntryUrl, resolveLogicalAssetUrl, type CheckOutcome } from './runtime';
import { getAssetGroupOverride, getCanaryGroup, setCanaryGroup } from './prefs';
import { METRIC_NAMES, inc, snapshot } from './metrics';
import { reportClientMetrics } from './metricsReporter';
import { syncSwState } from './swBridge';

/** 资源根；未配置且不在引导态时返回 null（热更默认关闭）。 */
export function assetBaseUrl(): string | null {
  const configured = import.meta.env.VITE_ASSET_BASE_URL;
  if (typeof configured === 'string' && configured.trim() !== '') {
    return configured.trim();
  }
  if (typeof window !== 'undefined') {
    const injected = (window as unknown as { __H5_ASSET_BASE__?: unknown }).__H5_ASSET_BASE__;
    if (typeof injected === 'string' && injected.trim() !== '') {
      return injected.trim();
    }
  }
  return null;
}

/** 某个 app 这次使用哪个组（覆盖 > 灰度组 > default）。 */
export function groupForApp(appId: string): string {
  return resolveGroup({
    assetGroup: getAssetGroupOverride(appId),
    canaryGroup: getCanaryGroup(),
  });
}

/**
 * 启动前会话：先回退连续失败的坏版本，再按指针键分桶登记本次启动，并同步 SW 状态。
 *
 * <p>每个指针键各自一条记录（{@code h5.boot.shell} / {@code h5.boot.<appId>}），互不覆盖。
 */
export function beginBootSession(
  appIds: readonly string[],
  pointer: PointerStore = localStoragePointer(),
): RecoveredBoot[] {
  const recovered = recoverIfCrashed(pointer);
  for (const item of recovered) {
    console.warn(`上一个版本连续启动失败，已回退：${item.key} → ${item.rolledBackTo ?? '内置版本'}`);
    inc(METRIC_NAMES.rollbacks);
  }
  if (recovered.length > 0) {
    // 回退立即上报（有票据才发；不阻塞启动流程）。
    void reportClientMetrics('rollback');
  }
  const shellBuild = pointer.get(SHELL_POINTER_KEY);
  if (shellBuild !== null && shellBuild !== '') {
    beginBoot(pointer, SHELL_POINTER_KEY, shellBuild, pointer.get(SHELL_PREVIOUS) ?? null);
  }
  for (const appId of appIds) {
    const key = appPointerKey(appId);
    const build = pointer.get(key);
    if (build !== null && build !== '') {
      beginBoot(pointer, key, build, pointer.get(appPreviousKey(appId)) ?? null);
    }
  }
  try {
    syncSwState(pointer, appIds);
  } catch {
    // 非浏览器环境 / SW 未就绪：忽略
  }
  return recovered;
}

/**
 * 检查并应用更新（不阻塞、不抛出）。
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
    const groups = Object.fromEntries(appIds.map((appId) => [
      appId,
      { assetGroup: getAssetGroupOverride(appId), canaryGroup: getCanaryGroup() },
    ]));
    const outcome = await checkForUpdates(appIds, groups, { roomId }, { baseUrl });
    if (Object.keys(outcome.failures).length > 0) {
      void reportClientMetrics('failure');
    }
    return outcome;
  } catch (error) {
    console.warn('资源热更检查失败，继续使用本地版本', error);
    inc(METRIC_NAMES.failures);
    void reportClientMetrics('failure');
    return null;
  }
}

/** 应用挂载成功时调用：清除全部启动记录（下次启动重新计数）。 */
export function markHealthy(pointer: PointerStore = localStoragePointer()): void {
  markBootHealthy(pointer);
}

/** 登录网关回显灰度组时调用，下次取清单即按新组（组名统一规范化）。 */
export function rememberCanaryGroup(group: string): void {
  setCanaryGroup(group);
}

/** 按逻辑名取 B 类资源地址（A5：UI 只写逻辑名）。 */
export function resolveLogicalAsset(appId: string, logical: string): string {
  const baseUrl = assetBaseUrl();
  if (baseUrl === null) {
    throw new Error('资源热更未启用（没有资源根）');
  }
  return resolveLogicalAssetUrl(appId, logical, baseUrl);
}

/** 按清单 entry 条目取 app 入口地址（A5）。 */
export function resolveAppEntry(appId: string): string {
  const baseUrl = assetBaseUrl();
  if (baseUrl === null) {
    throw new Error('资源热更未启用（没有资源根）');
  }
  return resolveEntryUrl(appId, baseUrl);
}

/** 指标快照（排查用；部署后可接到服务端上报）。 */
export function updateMetrics(): Record<string, number> {
  return snapshot();
}
