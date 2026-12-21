package com.zyd.game.risk;

/**
 * <b>实体键</b>：快照里除玩家 id 之外的实体（账号 / 设备 / IP / 联盟…）。
 *
 * <p>类型短码与 {@link RiskEntitySignal} 一致（{@code a} / {@code d} / {@code i} / {@code u} / {@code g}），
 * 这样信号写入端与快照读取端用的是同一套命名，不需要第二份映射表。
 *
 * @param type 实体类型短码
 * @param id   实体 id
 */
public record EntityKey(String type, String id) {

    public EntityKey {
        if (type == null || type.isBlank() || id == null || id.isBlank()) {
            throw new IllegalArgumentException("type / id 不能为空");
        }
    }
}
