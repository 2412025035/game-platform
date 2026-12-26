/**
 * 页面 / 引导脚本 → Service Worker 的状态同步。
 *
 * <p>SW 无法读页面 localStorage，也不知道当前生效的是哪个 build；
 * 因此在「启动恢复后」「更新切换后」主动 postMessage 一份生效状态（buildId + 各文件 integrity），
 * SW 把它存进 {@code h5-meta} 桶，用于缓存未命中时的 SRI 校验与旧桶服务。
 */
import type { AppManifest, ManifestFile, ShellManifest } from './manifest';
import { SHELL_POINTER_KEY, appPointerKey, type PointerStore } from './loader';
import { SW_MESSAGE_SET_ACTIVE, emptySwState, type SwBuildState, type SwState } from './swCore';

/** 已知的清单（可选；没有时仍然同步 buildId，只是 SW 不做 SRI 写桶）。 */
export interface KnownManifests {
  shell?: ShellManifest | null;
  apps?: Record<string, AppManifest | undefined>;
}

function filesOf(files: readonly ManifestFile[]): Record<string, string> {
  const result: Record<string, string> = {};
  for (const file of files) {
    result[file.path] = file.integrity;
  }
  return result;
}

/** 由指针（与已知清单）拼出要同步给 SW 的生效状态。 */
export function buildSwState(
  pointer: PointerStore,
  appIds: readonly string[],
  manifests: KnownManifests = {},
): SwState {
  const state = emptySwState();
  const shellManifest = manifests.shell ?? null;
  const shellBuildId = pointer.get(SHELL_POINTER_KEY) ?? shellManifest?.shellBuildId ?? null;
  if (shellBuildId !== null && shellBuildId !== '') {
    const files = shellManifest !== null && shellManifest.shellBuildId === shellBuildId
      ? filesOf(shellManifest.files)
      : {};
    state.shell = { buildId: shellBuildId, files };
  }
  for (const appId of appIds) {
    const buildId = pointer.get(appPointerKey(appId));
    if (buildId === null || buildId === '') {
      continue;
    }
    const manifest = manifests.apps?.[appId];
    const files = manifest !== undefined && manifest.buildId === buildId ? filesOf(manifest.files) : {};
    const entry: SwBuildState = { buildId, files };
    state.apps[appId] = entry;
  }
  return state;
}

/** 把消息发给当前页的 SW（controller 与 active 各发一次，覆盖首次注册尚未接管页面的情况）。 */
export function postToServiceWorker(message: unknown): void {
  if (typeof navigator === 'undefined' || navigator.serviceWorker === undefined) {
    return;
  }
  try {
    navigator.serviceWorker.controller?.postMessage(message);
  } catch {
    // 忽略
  }
  void navigator.serviceWorker.ready
    .then((registration) => {
      registration.active?.postMessage(message);
    })
    .catch(() => undefined);
}

/** 同步生效状态到 SW。 */
export function notifySwState(state: SwState): void {
  postToServiceWorker({ type: SW_MESSAGE_SET_ACTIVE, state });
}

/** 由指针与已知清单同步生效状态（启动恢复后、更新检查后调用）。 */
export function syncSwState(
  pointer: PointerStore,
  appIds: readonly string[],
  manifests: KnownManifests = {},
): SwState {
  const state = buildSwState(pointer, appIds, manifests);
  notifySwState(state);
  return state;
}
