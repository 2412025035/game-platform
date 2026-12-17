package com.zyd.game.risk;

/**
 * <b>白名单维度</b>：压测号、压测机、压测网段各自可独立加白。
 *
 * <p><b>为什么不只按账号</b>：压测时同一台机器会起很多连接，账号可以随便造；
 * 只看账号 ID 既加不全，也挡不住「拿真实玩家号来压测」。设备/IP/环境一起看才可靠。
 */
public enum WhitelistTargetType {

    /** 账号 ID。 */
    ACCOUNT_ID,

    /** 用户（角色）ID。 */
    USER_ID,

    /** 设备指纹 / {@code FacilityId}。 */
    DEVICE_ID,

    /** IP 段（前缀匹配，例如 {@code 10.0.0.}）。 */
    IP_SEGMENT,

    /** 压测工具标记（如 {@code windowbench}）。 */
    BENCH_TAG
}
