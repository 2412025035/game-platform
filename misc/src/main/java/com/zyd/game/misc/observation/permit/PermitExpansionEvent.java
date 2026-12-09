package com.zyd.game.misc.observation.permit;

import java.util.Objects;

/**
 * <b>一次额度扩容的事实</b>（一表格，一记录）。字段与 actor 侧的
 * {@code ActorPermitExpansion} 一一对应，但<b>刻意不引用那个类型</b>：
 * 本模块不认识 actor 包（见 {@code package-info}），映射由组合根完成。
 *
 * @param occurredAtMs   扩容生效时刻（毫秒时间戳，UTC 口径；与 {@code gm_audit_log} 同一约定）
 * @param nodeId         发生扩容的节点标识（游戏服填自己的 serverId / 节点名；未知时为空串）
 * @param module        模块名
 * @param profile        actor 档位名（{@code GLOBAL} / {@code SWORN}）
 * @param fromPermit     扩容前额度
 * @param toPermit       扩容后额度
 * @param deniedInWindow 触发这次扩容的本周期"拿不到额度"次数（精确计数，不是采样）
 * @param maxPermits     模块自己声明的额度上限
 */
public record PermitExpansionEvent(
        long occurredAtMs,
        String nodeId,
        String module,
        String profile,
        int fromPermit,
        int toPermit,
        long deniedInWindow,
        int maxPermits
) {

    public PermitExpansionEvent {
        Objects.requireNonNull(module, "module 不能为 null");
        Objects.requireNonNull(profile, "profile 不能为 null");
        // 空串而不是 null：列是 NOT NULL，而「不知道是哪个节点」在部署里是常见状态
        // （单进程本地开发）。让数据库列保持 NOT NULL 比到处写 IS NULL 判断更省事。
        nodeId = nodeId == null ? "" : nodeId;
    }

    /**
     * 一行摘要。日志与 GM 页面都用它，避免两处各写一句。
     */
    public String summary() {
        return "node=" + nodeId
                + ", module=" + module
                + ", profile=" + profile
                + ", permit=" + fromPermit + "->" + toPermit
                + ", maxPermits=" + maxPermits
                + ", deniedInWindow=" + deniedInWindow;
    }
}
