/**
 * 热更运行时：把「解析组 → 更新外壳 → 更新 app → 启动失败回退」串成一条。
 *
 * <h2>更新时机（决策 C）</h2>
 * 不在房间时静默更新、下次进入生效；在牌桌内只登记「有新版」，由界面提示，
 * 不在这里主动刷新——刷新会打断正在进行的对局（尽管服务端能全量恢复局面）。
 *
 * <h2>为什么失败不抛出</h2>
 * 更新是增强而不是启动前提：清单 404、网络抖动、某个 app 坏掉，
 * 都应该「继续用本地版本」，而不是让游戏进不去。失败进 {@link CheckOutcome#failures}，由界面决定是否提示。
 *
 * <h2>更新完成后的收尾（A2 / A5）</h2>
 * <ul>
 *   <li>裁剪本地缓存桶，只保留当前 + 上一代（外壳与各 app 各自保留）——配额清理；</li>
 *   <li>同步生效状态给 Service Worker（当前 buildId 与各文件 integrity）；</li>
 *   <li>登记各 app 当前清单，供 {@code logical} 逻辑名与入口解析使用。</li>
 * </ul>
 */
import { entryUrlOf, logicalUrlOf } from './assets';
import { resolveGroup, type GroupInputs } from './groups';
import {
  cacheStorageAssets,
  keepBuckets,
  localStoragePointer,
  updateApp,
  updateShell,
  type LoaderEnv,
  type UpdateResult,
} from './loader';
import type { AppManifest, ShellManifest } from './manifest';
import { METRIC_NAMES, inc } from './metrics';
import { syncSwState } from './swBridge';

/** 更新检查的结果。 */
export interface CheckOutcome {
  shell: UpdateResult | null;
  apps: Record<string, UpdateResult>;
  /** 有新版但当前不宜刷新（在房间内）。 */
  deferred: boolean;
  /** 已经尝试裁剪缓存（保留当前 + 上一代）。 */
  pruned?: boolean;
  /** 失败的项：错误信息（不阻断其他 app）。 */
  failures: Record<string, string>;
}

/** 是否处于「不宜打断」的状态（在房间里）。 */
export interface RuntimeContext {
  /** 当前房间号，空串表示不在房间。 */
  roomId: string;
}

/** 当前生效的 app 清单（逻辑名 / 入口解析用）。 */
const activeManifests = new Map<string, AppManifest>();

/** 登记当前生效清单（A5：让 logical 映射不再是孤岛）。 */
export function rememberAppManifest(manifest: AppManifest): void {
  activeManifests.set(manifest.appId, manifest);
}

/** 读已登记的清单；没有则为 null。 */
export function activeAppManifest(appId: string): AppManifest | null {
  return activeManifests.get(appId) ?? null;
}

/** 清空登记（单测用）。 */
export function clearActiveManifests(): void {
  activeManifests.clear();
}

/**
 * 解析 app 的 B 类资源（纹理/音频等）地址：代码只写逻辑名，不写哈希文件名。
 *
 * @throws 清单未加载或逻辑名不存在
 */
export function resolveLogicalAssetUrl(appId: string, logical: string, baseUrl: string): string {
  const manifest = activeManifests.get(appId);
  if (manifest === undefined) {
    throw new Error(`应用 ${appId} 的清单尚未加载`);
  }
  return logicalUrlOf(manifest, logical, baseUrl);
}

/** 解析 app 的入口文件地址（清单中的 entry 条目）。 */
export function resolveEntryUrl(appId: string, baseUrl: string): string {
  const manifest = activeManifests.get(appId);
  if (manifest === undefined) {
    throw new Error(`应用 ${appId} 的清单尚未加载`);
  }
  const url = entryUrlOf(manifest, baseUrl);
  if (url === null) {
    throw new Error(`应用 ${appId} 的清单缺少入口文件`);
  }
  return url;
}

/**
 * 检查并应用更新。
 *
 * @param appIds 需要检查的应用
 * @param groups 每个 app 的解析输入（缺省时用 default）
 * @param context 当前运行态（决定是否延后）
 * @param env    依赖注入
 */
export async function checkForUpdates(
  appIds: readonly string[],
  groups: Record<string, GroupInputs>,
  context: RuntimeContext,
  env: LoaderEnv,
): Promise<CheckOutcome> {
  const failures: Record<string, string> = {};
  let shell: UpdateResult | null = null;
  try {
    shell = await updateShell(env);
    if (shell.updated) {
      inc(METRIC_NAMES.shellUpdated);
    } else {
      inc(METRIC_NAMES.unchanged);
    }
  } catch (error) {
    failures.shell = messageOf(error);
    inc(METRIC_NAMES.failures);
  }

  const apps: Record<string, UpdateResult> = {};
  const appManifests: Record<string, AppManifest | undefined> = {};
  for (const appId of appIds) {
    try {
      const group = resolveGroup(groups[appId] ?? {});
      const result = await updateApp(appId, group, env);
      apps[appId] = result;
      if (result.manifest !== undefined && 'appId' in result.manifest && result.manifest.appId === appId) {
        appManifests[appId] = result.manifest;
        rememberAppManifest(result.manifest);
      }
      if (result.updated) {
        inc(METRIC_NAMES.appUpdated);
      } else {
        inc(METRIC_NAMES.unchanged);
      }
    } catch (error) {
      failures[appId] = messageOf(error);
      inc(METRIC_NAMES.failures);
    }
  }

  const anyUpdated = (shell?.updated ?? false) || Object.values(apps).some((app) => app.updated);
  const deferred = anyUpdated && context.roomId !== '';
  if (deferred) {
    inc(METRIC_NAMES.deferred);
  }

  // 收尾：清旧桶（保留当前 + 上一代）、同步 SW 状态（即使本次只是比对了清单，也顺带校正 buildId）。
  const pointer = env.pointer ?? localStoragePointer();
  let pruned = false;
  if (anyUpdated) {
    try {
      const cache = env.cache ?? cacheStorageAssets();
      await cache.prune(keepBuckets(appIds, pointer));
      pruned = true;
    } catch {
      // 配额清理失败不影响本次更新结果
    }
  }
  const shellManifest: ShellManifest | null =
    shell?.manifest !== undefined && 'shellBuildId' in shell.manifest ? shell.manifest : null;
  try {
    syncSwState(pointer, appIds, { shell: shellManifest, apps: appManifests });
  } catch {
    // SW 未就绪 / 非浏览器环境：忽略
  }

  return {
    shell,
    apps,
    deferred,
    pruned,
    failures,
  };
}

/**
 * 启动失败回退：把指针恢复到上一个已知可用的 buildId。
 *
 * @param key   指针键（shell 或 app）
 * @param previous 上一个 buildId（没有则移除指针，回到内置版本）
 */
export function rollback(env: LoaderEnv, key: 'shell' | string, previous: string | null): void {
  const pointer = env.pointer ?? localStoragePointer();
  const pointerKey = key === 'shell' ? 'h5.shell.buildId' : `h5.app.buildId.${key}`;
  if (previous === null) {
    pointer.remove(pointerKey);
  } else {
    pointer.set(pointerKey, previous);
  }
  inc(METRIC_NAMES.rollbacks);
}

function messageOf(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}
