package com.zyd.game.misc.zone;

import java.util.Objects;

/**
 * 一个逻辑区服的<b>身份与静态属性</b>。
 *
 * <p><b>定位</b>：战区计算的唯一输入单元。它<b>不含</b>地址（{@code Host:Port}）、在线人数、
 * 数据库对象 —— 那些是部署与运行期信息，进到这里会让「换机器」看起来像「改区服」。
 *
 * @param zoneId       逻辑区服 id（稳定身份；被回收重用是上层的事，本模块按值比较）
 * @param name         展示名（只用于输出与排查，不参与任何计算）
 * @param openTimeMs   开服时间（毫秒时间戳）；开服天数按调用方给的 {@code basisMs} 计算，不看墙上时钟
 * @param status       运行状态；筛选时按规则里声明的集合判断
 * @param resourceId   所属<b>合服单元</b>（同一单元内的服不可拆散，见 {@link ZoneResourceDefinition}）
 * @param isolationKey 隔离域（例如地域/渠道）。{@code null} = 不分区。
 *                     非 {@code null} 时，同一战区内<b>不允许</b>混入不同隔离域 —— 这条校验是
 *                     「跨地域合服」这类事故的唯一防线，所以它必须在规则里显式声明才生效，
 *                     不能由本类型猜测
 */
public record ZoneDefinition(int zoneId, String name, long openTimeMs, ZoneStatus status,
                             int resourceId, String isolationKey) {

    public ZoneDefinition {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(status, "status");
        if (zoneId <= 0) {
            throw new IllegalArgumentException("zoneId 必须为正：" + zoneId);
        }
    }

    /** 开服到 {@code basisMs} 之间的整天数；{@code basisMs} 早于开服时间时返回负数。 */
    public long openDaysAt(long basisMs) {
        return Math.floorDiv(basisMs - openTimeMs, 86_400_000L);
    }
}
