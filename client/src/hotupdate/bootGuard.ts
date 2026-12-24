/**
 * 启动崩溃保护：新版本连启动都失败时，自动把指针退回上一个版本。
 *
 * <h2>一次启动 = begin → 健康标记</h2>
 * 启动时记下「这次要加载的 buildId 与上一个 buildId，尝试次数 +1」；
 * 应用真正挂载成功后删除记录。若加载中途崩溃，记录会留到下次启动，
 * 尝试次数达到上限即回退指针并重载。
 *
 * <h2>为什么上限不是 1</h2>
 * 偶发失败（网络抖动导致的半包、临时内存不足）不该直接判死；
 * 同一个 build 连续失败 {@link MAX_ATTEMPTS} 次才回退，既容忍偶发又不会无限崩溃循环。
 *
 * <p>回退后记录被清除，旧版本若也失败会从它自己的记录重新计数，
 * 最终跨度到 {@code previous=null} 时移除指针，退回构建内置版本。
 */
import type { PointerStore } from './loader';

/** 启动记录在存储里的键。 */
export const BOOT_KEY = 'h5.boot';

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

/**
 * 读启动记录。
 *
 * <p>存储里的内容可能被手工改坏（或来自旧格式），任何不合法都当成「没有记录」，
 * 宁可不回退，也不因一条坏数据把指针写乱。
 */
export function readBootRecord(pointer: PointerStore): BootRecord | null {
  const raw = pointer.get(BOOT_KEY);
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
  if (typeof record.key !== 'string' || record.key === ''
      || typeof record.buildId !== 'string' || record.buildId === '') {
    return null;
  }
  const attempts = typeof record.attempts === 'number' && Number.isFinite(record.attempts) ? record.attempts : 0;
  const previous = typeof record.previous === 'string' ? record.previous : null;
  return { key: record.key, buildId: record.buildId, previous, attempts };
}

/** 开始一次启动：同一个 build 再次启动时次数累加，换了 build 则重新计数。 */
export function beginBoot(pointer: PointerStore, key: string, buildId: string, previous: string | null): BootRecord {
  const existing = readBootRecord(pointer);
  const attempts = existing !== null && existing.buildId === buildId ? existing.attempts + 1 : 1;
  const record: BootRecord = { key, buildId, previous, attempts };
  pointer.set(BOOT_KEY, JSON.stringify(record));
  return record;
}

/** 应用挂载成功：清除记录（下次启动重新计数）。 */
export function markBootHealthy(pointer: PointerStore): void {
  pointer.remove(BOOT_KEY);
}

/** 是否已经连续失败到该回退。 */
export function shouldRollback(record: BootRecord | null, max: number = MAX_ATTEMPTS): boolean {
  return record !== null && record.attempts >= max;
}

/**
 * 若上次启动连续失败，回退指针并清除记录。
 *
 * @return 回退的结果；不需要回退时为 null
 */
export function recoverIfCrashed(pointer: PointerStore, max: number = MAX_ATTEMPTS): { key: string; rolledBackTo: string | null } | null {
  const record = readBootRecord(pointer);
  if (!shouldRollback(record, max) || record === null) {
    return null;
  }
  if (record.previous === null) {
    pointer.remove(record.key);
  } else {
    pointer.set(record.key, record.previous);
  }
  pointer.remove(BOOT_KEY);
  return { key: record.key, rolledBackTo: record.previous };
}
