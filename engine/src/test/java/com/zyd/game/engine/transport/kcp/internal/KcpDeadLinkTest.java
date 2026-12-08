package com.zyd.game.engine.transport.kcp.internal;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * P1-2：KCP 在<b>长时间收不到 ACK</b> 时必须进入死链（{@code state = -1}）。
 *
 * <h2>为什么这条重要</h2>
 * 引擎的定时器（{@code KcpNettyEngine.afterBind}）每次推进后检查 {@code isDead()}，
 * 并把死链会话按 {@code KCP_DEAD_LINK} 关掉。改造前这条检查只在 {@code channelRead0} 里 ——
 * 而对端"彻底静默"时它<b>根本不进</b> {@code channelRead0}，于是死链会一直占着会话表与重传窗口，
 * 直到空闲踢出（默认小时级）。
 * <p>
 * 本用例直接驱动 {@link Kcp}（不依赖端口/线程），守的是"定时器那一步有意义"这个前提：
 * 如果死链逻辑坏了，引擎的 {@code isDead()} 检查永远是 false。
 *
 * <h2>为什么用 {@code nodelay(2, ...)}</h2>
 * 默认模式（{@code nodelay == 0}）下每次重传 RTO 翻倍，20 次重传要等约 28 小时；
 * 本用例用合成时钟大步推进，但为了让第 20 次重传真的发生，选 {@code nodelay == 2}
 * （RTO 线性增长，20 次约 2 秒），这样"60 秒一跳"必然覆盖每一次 resendts。
 *
 * <p>并发约定：单线程；{@link Kcp} 非线程安全（契约如此）。
 */
public class KcpDeadLinkTest {

    @Test
    public void kcpMarksItselfDeadWhenNoAckEverArrives() {
        Kcp kcp = new Kcp(7);
        kcp.setOutput((data, offset, length, k) -> {
            // 出口丢弃：模拟"数据发出去了但永远没有 ACK 回来"
        });
        // nodelay=2、interval=10、fastResend=1、关闭拥塞控制：让 RTO 线性增长，20 次重传在合成时钟下可达。
        kcp.nodelay(2, 10, 1, 1);

        int sent = kcp.send(new byte[]{1, 2, 3}, 0, 3);
        assertTrue("send 必须成功，实际返回 " + sent, sent >= 0);

        int now = 0;
        for (int i = 0; i < 100 && !kcp.isDead(); i++) {
            now += 60_000;
            kcp.update(now);
        }

        assertTrue("长时间收不到 ACK 必须进入死链（否则引擎永远不知道该关掉这条会话）", kcp.isDead());
    }
}
