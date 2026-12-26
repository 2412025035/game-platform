/**
 * 启动崩溃保护：新版本连启动都失败时，自动把指针退回上一个版本。
 *
 * <h2>一次启动 = begin → 健康标记</h2>
 * 启动时记下「这次要加载的 buildId 与上一个 buildId，尝试次数 +1」；
 * 应用真正挂载成功后删除记录。若加载中途崩溃，记录会留到下次启动，
 * 尝试次数达到上限即回退指针并重载。
 *
 * <h2>为什么按指针键分桶</h2>
 * 外壳与每个 app 的启动互不影响：共用一个 {@code h5.boot} 键会互相覆盖（后写盖前写），
 * 多游戏时一个坏包会把另一个 app 的计数冲掉。因此每个指针键各有一条记录：
 * {@code h5.boot.shell}、{@code h5.boot.<appId>}。
 *
 * <h2>为什么上限不是 1</h2>
 * 偶发失败（网络抖动导致的半包、临时内存不足）不该直接判死；
 * 同一个 build 连续失败 {@link MAX_ATTEMPTS} 次才回退，既容忍偶发又不会无限崩溃循环。
 *
 * <p>回退后记录被清除，旧版本若也失败会从它自己的记录重新计数，
 * 最终跨度到 {@code previous=null} 时移除指针，退回构建内置版本。
 */
import { SHELL_POINTER_KEY, type PointerStore } from './loader';

/** 启动记录键前缀：每个指针键对应 {@code h5.boot.<key>}。 */
export const BOOT_KEY_PREFIX = 'h5.boot.';

/** 旧版单一键（仅作清理，读取时不再使用）。 */
export const LEGACY_BOOT_KEY = 'h5.boot';

const APP_POINTER_PREFIX = 'h5.app.buildId.';

/** 同一 build 连续失败多少次判定为坏版本。 */
export const MAX_ATTEMPTS = 3;

/** 一次启动的尝试记录。 */
export interface BootRecord {
  /** 被加载的指针键，例如 {@code h5.shell.buildId}。 */
  key: string;
  /** 这次尝试的 buildId。 */
  buildId: string;
  /** 上一个已知可用的 buildId；null 表示内置版本。 */
  previous: string | null;
  /** 连续尝试次数。 */
  attempts: number;
}

/** 一次回退的结果。 */
export interface RecoveredBoot {
  key: string;
  rolledBackTo: string | null;
}

/** 指针键对应的启动记录键（按指针键分桶）。 */
export function bootKeyOf(pointerKey: string): string {
  if (pointerKey === SHELL_POINTER_KEY) {
    return `${BOOT_KEY_PREFIX}shell`;
  }
  if (pointerKey.startsWith(APP_POINTER_PREFIX)) {
    return `${BOOT_KEY_PREFIX}${pointerKey.slice(APP_POINTER_PREFIX.length)}`;
  }
  return `${BOOT_KEY_PREFIX}${pointerKey}`;
}

function parseRecord(raw: string | null, expectedKey: string): BootRecord | null {
  if (raw === null) {
    return null;
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return null;
  }
  if (parsed === null || typeof parsed !== 'object') {
    return null;
  }
  const record = parsed as Record<string, unknown>;
  if (typeof record.key !== 'string' || record.key === '' || record.key !== expectedKey
      || typeof record.buildId !== 'string' || record.buildId === '') {
    return null;
  }
  const attempts = typeof record.attempts === 'number' && Number.isFinite(record.attempts) ? record.attempts : 0;
  const previous = typeof record.previous === 'string' && record.previous !== '' ? record.previous : null;
  return { key: record.key, buildId: record.buildId, previous, attempts };
}

/**
 * 读某个指针键的启动记录。
 *
 * <p>存储里的内容可能被手工改坏（或来自旧格式），任何不合法都当成「没有记录」，
 * 宁可不回退，也不因一条坏数据把指针写乱。
 */
export function readBootRecord(pointer: PointerStore, pointerKey: string): BootRecord | null {
  return parseRecord(pointer.get(bootKeyOf(pointerKey)), pointerKey);
}

/** 开始一次启动：同一个指针键的同一个 build 再次启动时次数累加，换了 build 则重新计数。 */
export function beginBoot(pointer: PointerStore, key: string, buildId: string, previous: string | null): BootRecord {
  const existing = readBootRecord(pointer, key);
  const attempts = existing !== null && existing.buildId === buildId ? existing.attempts + 1 : 1;
  const record: BootRecord = { key, buildId, previous: previous === '' ? null : previous, attempts };
  pointer.set(bootKeyOf(key), JSON.stringify(record));
  return record;
}

/**
 * 应用挂载成功：清除启动记录（下次启动重新计数）。
 *
 * @param pointerKeys 指定要清理的指针键；缺省时清理全部 {@code h5.boot.*} 记录
 */
export function markBootHealthy(pointer: PointerStore, pointerKeys?: readonly string[]): void {
  if (pointerKeys !== undefined) {
    for (const key of pointerKeys) {
      pointer.remove(bootKeyOf(key));
    }
    return;
  }
  for (const key of pointer.keys?.() ?? []) {
    if (key.startsWith(BOOT_KEY_PREFIX)) {
      pointer.remove(key);
    }
  }
  pointer.remove(LEGACY_BOOT_KEY);
}

/** 是否已经连续失败到该回退。 */
export function shouldRollback(record: BootRecord | null, max: number = MAX_ATTEMPTS): boolean {
  return record !== null && record.attempts >= max;
}

/**
 * 若上次启动连续失败，逐个回退指针并清除对应记录。
 *
 * @param keys 需要检查的指针键；缺省时扫描全部 {@code h5.boot.*} 记录
 * @return 每个发生回退的结果（按指针键分桶，互不影响）
 */
export function recoverIfCrashed(
  pointer: PointerStore,
  keys?: readonly string[],
  max: number = MAX_ATTEMPTS,
): RecoveredBoot[] {
  const bootKeys = keys !== undefined
    ? keys.map(bootKeyOf)
    : (pointer.keys?.() ?? []).filter((key) => key.startsWith(BOOT_KEY_PREFIX));
  const recovered: RecoveredBoot[] = [];
  for (const bootKey of bootKeys) {
    const raw = pointer.get(bootKey);
    if (raw === null) {
      continue;
    }
    let rawKey: unknown;
    try {
      rawKey = (JSON.parse(raw) as Record<string, unknown>).key;
    } catch {
      rawKey = null;
    }
    if (typeof rawKey !== 'string' || rawKey === '') {
      continue;
    }
    const record = parseRecord(raw, rawKey);
    if (record === null || !shouldRollback(record, max)) {
      continue;
    }
    if (record.previous === null) {
      pointer.remove(record.key);
    } else {
      pointer.set(record.key, record.previous);
    }
    pointer.remove(bootKey);
    recovered.push({ key: record.key, rolledBackTo: record.previous });
  }
  return recovered;
}
