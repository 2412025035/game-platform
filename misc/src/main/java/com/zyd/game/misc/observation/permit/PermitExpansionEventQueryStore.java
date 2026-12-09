package com.zyd.game.misc.observation.permit;

import java.util.List;

/**
 * 扩容记录的<b>只读查询端口</b>（GM 用）。
 *
 * <p><b>为什么单独一个接口，而不是把查询塞进 {@link PermitExpansionEventStore}</b>：
 * 写侧只在游戏服、读侧只在 GM；两边共用一个接口会让 GM 也能拿到写方法
 * （而 GM 改额度是明确要避免的方向，见 {@code package-info}）。
 *
 * @see JdbcPermitExpansionEventQueryStore
 */
public interface PermitExpansionEventQueryStore {

    /**
     * 查询一页（按 {@code OccurredAtMs} 倒序），返回行数不超过 {@code query.limit()}。
     *
     * @param query 已规范化的查询
     * @return 本页行；无数据时为空列表
     */
    List<PermitExpansionEvent> find(PermitExpansionEventQuery query);

    /**
     * 是否还有下一页。
     *
     * @param query 已规范化的查询（用它的 limit/offset 判断）
     * @return {@code true} 表示还有下一页
     */
    boolean hasMore(PermitExpansionEventQuery query);
}
