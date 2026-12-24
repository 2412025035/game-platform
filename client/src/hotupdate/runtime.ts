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
 */
import { resolveGroup, type GroupInputs } from './groups';
import { localStoragePointer, updateApp, updateShell, type LoaderEnv, type UpdateResult } from './loader';
import { METRIC_NAMES, inc } from './metrics';

/** 更新检查的结果。 */
export interface CheckOutcome {
  shell: UpdateResult | null;
  apps: Record<string, UpdateResult>;
  /** 有新版但当前不宜刷新（在房间内）。 */
  deferred: boolean;
  /** 失败的项：错误信息（不阻断其他 app）。 */
  failures: Record<string, string>;
}

/** 是否处于「不宜打断」的状态（在房间里）。 */
export interface RuntimeContext {
  /** 当前房间号，空串表示不在房间。 */
  roomId: string;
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
  for (const appId of appIds) {
    try {
      const group = resolveGroup(groups[appId] ?? {});
      apps[appId] = await updateApp(appId, group, env);
      if (apps[appId].updated) {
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
  return {
    shell,
    apps,
    deferred,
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
