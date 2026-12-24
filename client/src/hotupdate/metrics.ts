/**
 * 热更指标：进程内计数器。
 *
 * <h2>为什么先做内存计数</h2>
 * 客户端没有常驻的指标出口（也不是每个部署都有监控），先统一成一个可查询的快照，
 * 由 {@code window.h5UpdateMetrics()} 暴露给排查用；以后要上报服务端只改这里，不改调用点。
 */
const counters = new Map<string, number>();

/** 已登记的指标名（文档与排查时按这个列表看）。 */
export const METRIC_NAMES = {
  shellUpdated: 'h5_update_shell_updated',
  appUpdated: 'h5_update_app_updated',
  failures: 'h5_update_failures',
  deferred: 'h5_update_deferred',
  rollbacks: 'h5_update_rollbacks',
  unchanged: 'h5_update_unchanged',
} as const;

/** 计数 +1（或 +delta）。 */
export function inc(name: string, delta = 1): void {
  counters.set(name, (counters.get(name) ?? 0) + delta);
}

/** 当前快照（拷贝，调用方改不到内部状态）。 */
export function snapshot(): Record<string, number> {
  return Object.fromEntries(counters);
}

/** 清空（单测用）。 */
export function reset(): void {
  counters.clear();
}
