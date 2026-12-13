package com.zyd.game.misc.node;

/**
 * 节点在集群里承担的<b>角色</b>。
 *
 * <p><b>为什么是多选集合而不是枚举单值</b>:一个进程可以同时是「游戏服 + GM 入口」或
 * 「跨服 + 发布角色」({@code WarZonePublishRole} 就是既读又写的受控发布者)。
 * 单值会让「同一台机器两件事都做」只能靠复制两行表达,而两行会漂移。
 *
 * <p>角色是<b>能力声明</b>,不是地址:地址在 {@link NodeRegistration} 上,归属语义(区服/战区)
 * 各自另有模型。
 */
public enum NodeRole {

    /** 游戏服:承载区服与玩家会话。 */
    GAME,

    /** 跨服:承载战区/分片。 */
    CROSS,

    /** GM 入口:查询与管理。 */
    GM,

    /** 登录/网关。 */
    LOGIN
}
