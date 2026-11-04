package com.zyd.game.windowbench.client;

import java.net.URI;
import java.time.Duration;

import com.zyd.game.windowbench.BenchLog;

/**
 * 按名字选载体。这是"协议不一定永远是 WebSocket"这条约束的<b>唯一落点</b>：
 * 新增一种连接方式，只需要在这里加一个分支 + 写一个 {@link Transport} 实现，
 * 压测编排、虚拟玩家、脚本、指标统计全都不用动。
 *
 * <pre>
 *        transport 名字           实现
 *        "websocket"  →  WebSocketTransport.Factory   （当前游戏服用这个）
 *        "udp"        →  UdpTransport.Factory         （2026-10-15 加：裸 UDP，一个数据报一条完整帧）
 *        "tcp"        →  RawTcpTransport.Factory      （待加：裸 TCP 长连接）
 * </pre>
 *
 * <h2>为什么不做成"自动探测"</h2>
 * 靠端口或握手去猜协议，一旦猜错，表现是"连上了但收不到响应"，
 * 排查方向会被带到协议编码上，非常费时。让使用者显式写出来，
 * 并且在名字不认识时<b>立刻列出可选值</b>，比猜要划算得多。
 */
public final class TransportSelector {

    public static final String WEBSOCKET = "websocket";

    /**
     * 裸 UDP（{@link UdpTransport}）。
     * <p>
     * <b>没有握手</b>：{@code open} 只绑定本地端口，{@code handshakeTimeout} 这个参数对它是
     * <b>无意义</b>的（不传、也不假装传）。可达性只能靠第一条请求的响应证明 —— 见
     * {@link UdpTransport} 类注释第 3 条。
     */
    public static final String UDP = "udp";

    private TransportSelector() {
    }

    /**
     * 建立一个绑定到目标地址的载体工厂。
     *
     * @param transport  载体名（{@code websocket} / {@code udp}）
     * @param target     目标地址
     * @param ioThreads  I/O 线程数；0 表示按实现默认
     * @throws IllegalArgumentException 载体名不认识
     */
    public static TransportFactory create(String transport, URI target, int ioThreads) {
        return create(transport, target, ioThreads, null);
    }

    /**
     * 同上，并指定"建连 + WS 握手"的等待上限。
     * <p>
     * 压测舰队一律走这个重载并传 {@code loginTimeout}：那个配置项原本<b>声明了却从没被用过</b>，
     * 而它正是这里缺的上界 —— 没有上界时，一个"TCP 连上了但握手永远不完成"的连接会把
     * 登录许可永久占住，整场压测再也登不进新玩家（实测 200 / 300 档卡在 100 个在线，
     * 而服务端侧完全健康）。
     * <p>
     * <b>UDP 分支忽略它</b>（UDP 没有握手可等），但会打一条 debug 日志说明"这个值在本次
     * 载体上不生效" —— 静默忽略一个显式传入的参数，正是本仓库反复强调的"配了不生效"。
     *
     * @param handshakeTimeout 上限；{@code null} 或非正值表示沿用载体默认（15s）
     */
    public static TransportFactory create(String transport, URI target, int ioThreads,
                                          Duration handshakeTimeout) {
        String normalized = transport == null ? WEBSOCKET : transport.trim().toLowerCase(java.util.Locale.ROOT);
        if (WEBSOCKET.equals(normalized) || "ws".equals(normalized) || "wss".equals(normalized)) {
            return new WebSocketTransport.Factory(target, ioThreads).withHandshakeTimeout(handshakeTimeout);
        }
        if (UDP.equals(normalized)) {
            if (handshakeTimeout != null && !handshakeTimeout.isZero() && !handshakeTimeout.isNegative()) {
                BenchLog.of(TransportSelector.class).debug(
                        "<TransportSelector> 载体是 udp，没有握手可等：本次忽略 handshakeTimeout={}",
                        handshakeTimeout);
            }
            return new UdpTransport.Factory(target, ioThreads);
        }
        throw new IllegalArgumentException("不支持的载体 '" + transport + "'；可选: " + WEBSOCKET + "、" + UDP
                + "（要加新载体请实现 Transport 并在 TransportSelector 里注册）");
    }

    /**
     * 从字符串解析目标地址。
     * <p>
     * 放在这里而不是让各调用点自己 {@code URI.create}：地址写错是最常见的一类配置错误，
     * 需要一个地方统一给出"期望的格式"，而不是让上层拿到 null 之后在别处空指针。
     */
    public static URI parseUri(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("目标地址为空（期望形如 ws://127.0.0.1:9100/ws）");
        }
        URI uri;
        try {
            uri = URI.create(text.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("无法解析目标地址: " + text
                    + "（期望形如 ws://127.0.0.1:9100/ws）", e);
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("目标地址缺少主机名: " + text
                    + "（期望形如 ws://127.0.0.1:9100/ws）");
        }
        return uri;
    }
}
