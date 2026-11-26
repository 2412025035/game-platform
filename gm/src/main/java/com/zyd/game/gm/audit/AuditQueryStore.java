package com.zyd.game.gm.audit;

import java.util.List;

/**
 * 审计查询出口（只读）。
 *
 * <p><b>为什么和 {@link AuditStore} 分开</b>：写是每条请求都要走的热路径，
 * 读是人工按需触发的低频操作，两者的实现约束完全不同（写要快、读要可过滤可翻页）。
 * 合成一个接口会让过滤链被迫依赖一个它用不到的读方法 ——
 * 也让「审计插件可写不可读」这种部署形态变得无处安放。
 *
 * <p><b>实现方必须遵守</b>：返回行数不超过 {@code query.limit()}
 * （多取的那一行只用来算「还有下一页」，不能返回给调用方），
 * 且排序稳定（当前约定按 {@code Id} 倒序：新的在前）。
 *
 * <p><b>并发</b>：会被并发调用，实现必须线程安全。
 */
public interface AuditQueryStore {

    /**
     * 按条件查询审计记录。
     *
     * @param query 已规范化的查询
     * @return 记录列表，按时间倒序（等价于 {@code Id} 倒序）；可能为空但不为 {@code null}
     */
    List<AuditEntry> find(AuditQuery query);
}
