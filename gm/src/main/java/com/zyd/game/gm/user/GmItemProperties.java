package com.zyd.game.gm.user;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 查物品快照要对端在哪（{@code gm.item.peer.*}）。
 *
 * <p><b>为什么不复用游戏服那份 peers 配置</b>：GM 只问<b>一个</b>目标（当前接的那台服），
 * 而游戏服的 {@code userCall.peers} 是「候选清单 + 路由」，属于所有者侧的拓扑。
 * 让 GM 去维护一份候选清单，等于让它承担路由职责 —— 那是所有者的活儿。
 *
 * <p><b>默认不配</b>：单机开发不一定起游戏服。此时查询接口会回
 * {@code 503 ITEM_PEER_NOT_CONFIGURED}，<b>不是</b>空背包 ——
 * 「连不上」与「没有物品」在页面上必须是两件事。
 *
 * @param peer 对端（游戏服）的互调地址与超时
 */
@ConfigurationProperties("gm.item")
public record GmItemProperties(Peer peer) {

    /**
     * 对端地址。
     *
     * @param host       主机；空白 = 未配置
     * @param port       互调端口；未配置或非法时按未配置处理
     * @param deadlineMs 单次调用超时；{@code <= 0} 时用 {@link #DEFAULT_DEADLINE_MS}
     * @param token      出站口令；对端配了 {@code userCall.token} 时必须一致
     */
    public record Peer(String host, Integer port, Long deadlineMs, String token) {
    }

    /**
     * 缺省超时：2 秒。
     *
     * <p>与所有者侧对端调用的口径一致（一次读库加一次编码，正常几十毫秒）。
     * 2 秒还没回来说明那台服有问题，继续等只会让管理页面转圈，
     * 而页面转圈时人往往会重复点击。
     */
    public static final long DEFAULT_DEADLINE_MS = 2_000L;
}
