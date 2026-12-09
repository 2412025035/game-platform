package com.zyd.game.misc.observation.permit;

import java.util.List;

/**
 * 扩容事实的<b>批量写入端口</b>（表 {@code platform_gm.actor_permit_expansion_log}）。
 *
 * <p><b>批量而不是单条</b>：调用方是 {@link PermitExpansionEventWriter} 的刷库线程，
 * 它天然按批消费。单条接口会诱使实现者每来一条就借一次连接，
 * 而这条链路的频率虽低、却完全没有理由为它多花往返。
 *
 * <p><b>幂等不要求</b>：本表没有唯一键（每行是一次独立事实），重放会产生重复行。
 * 之所以可以接受：写入端只有「一次成功 / 整批失败重试」，没有跨进程回放；
 * 万一重复，GM 看到的是同一条扩容两次 —— 不影响判断，也不影响任何业务。
 *
 * @see JdbcPermitExpansionEventStore
 */
public interface PermitExpansionEventStore {

    /**
     * 批量写入。实现必须<b>要么整批成功、要么抛异常</b>：调用方靠异常判断"要不要重试这一批"。
     *
     * @param events 待写事件；空列表应直接返回（不借连接）
     */
    void insertBatch(List<PermitExpansionEvent> events);
}
