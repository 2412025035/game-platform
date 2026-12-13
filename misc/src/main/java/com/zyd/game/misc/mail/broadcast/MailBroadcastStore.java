package com.zyd.game.misc.mail.broadcast;

import java.util.List;
import java.util.Optional;

/** platform_gm 广播模板端口。GM 创建/停止，mainserver 按区只读。 */
public interface MailBroadcastStore {

    /** 幂等键查找（操作员隔离）。 */
    Optional<MailBroadcast> findByIdempotencyKey(String operator, String idempotencyKey);

    Optional<MailBroadcast> find(long broadcastId);

    /** 模板与冻结区集合必须在同一低频控制面事务中写入。 */
    void insert(long broadcastId, String operator, MailBroadcastDraft draft);

    /** ACTIVE -> TERMINATED；返回 false = 不存在或早已停止。 */
    boolean terminate(long broadcastId, long nowMs);

    /** 当前对该原始区生效的模板；ALL 与冻结区命中的行合并，按创建时间倒序。 */
    List<MailBroadcast> listForOriginZone(int originZoneId, long nowMs, int limit);
}
