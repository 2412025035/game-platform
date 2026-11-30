package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.windowbench.fleet.RendezvousStat;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 守 {@link Rendezvous}：跨玩家会合点的取值语义、有界等待、计数与重置。
 *
 * <h2>为什么这些用例值得单独写（而不是只在端到端里验）</h2>
 * 会合点是多玩家交互的<b>唯一</b>共享状态，它一旦错就是"串组"这种最难查的缺陷：
 * 第 1 组的队员拿到第 0 组的队号，两边的请求<b>全都成功</b>，
 * 报告上一切正常 —— 只有"谁进了谁的队"能看出问题。所以"key 不串"这条必须在
 * 单元层固定，端到端只能当补充。
 */
public class RendezvousTest {

    @Test
    public void takeReturnsTheValuePublishedUnderTheSameKey() throws Exception {
        Rendezvous rendezvous = new Rendezvous();
        rendezvous.publish("teamId", "0", "101");
        rendezvous.publish("teamId", "1", "102");

        assertEquals("101", rendezvous.take("teamId", "0", 1000));
        assertEquals("102", rendezvous.take("teamId", "1", 1000));
    }

    @Test
    public void keysDoNotCrossTalk() throws Exception {
        Rendezvous rendezvous = new Rendezvous();
        rendezvous.publish("teamId", "0", "101");

        // 第 1 组去取第 0 组的值：必须取不到。这是"确定性配对"的全部意义 ——
        // 若这里能取到，两组会互相抢，而每一条请求都会成功（串组不可见）。
        assertNull("不同 key 之间不能互相取到", rendezvous.take("teamId", "1", 20));
        assertEquals("101", rendezvous.take("teamId", "0", 1000));
    }

    @Test
    public void channelsAreIndependent() throws Exception {
        Rendezvous rendezvous = new Rendezvous();
        rendezvous.publish("teamId", "0", "101");
        assertNull("不同通道之间不能互相取到", rendezvous.take("otherChannel", "0", 20));
        assertEquals("101", rendezvous.take("teamId", "0", 1000));
    }

    @Test
    public void multiplePublishersQueueUpForTake() throws Exception {
        // 抢单模型（key 固定）靠的就是"多条排队、逐个取走"。
        Rendezvous rendezvous = new Rendezvous();
        rendezvous.publish("teamId", "any", "101");
        rendezvous.publish("teamId", "any", "102");

        assertEquals("101", rendezvous.take("teamId", "any", 1000));
        assertEquals("102", rendezvous.take("teamId", "any", 1000));
        assertNull(rendezvous.take("teamId", "any", 20));
    }

    @Test
    public void waitIsBoundedAndCountedAsWaitedOut() throws Exception {
        Rendezvous rendezvous = new Rendezvous();
        long start = System.nanoTime();
        assertNull(rendezvous.take("teamId", "0", 50));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // 有界：这个工程在"无上界等待"上吃过亏（WebSocket 握手没有上界 → 整轮静默卡死），
        // 所以这里必须证明"到点就返回"，而不是"最终会返回"。
        assertTrue("等待必须有界，实测 " + elapsedMs + "ms", elapsedMs < 2000);

        RendezvousStat stat = rendezvous.stats().get(0);
        assertEquals(0, stat.published());
        assertEquals(0, stat.taken());
        assertEquals("等超时必须被计数 —— 它是判定「前提没成立」的唯一精确信号",
                1, stat.waitedOut());
        assertFalse(stat.healthy());
    }

    @Test
    public void nonPositiveTimeoutPollsOnceWithoutWaiting() throws Exception {
        Rendezvous rendezvous = new Rendezvous();
        long start = System.nanoTime();
        assertNull(rendezvous.take("teamId", "0", 0));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue("0 表示只查一次、不等，实测 " + elapsedMs + "ms", elapsedMs < 1000);
    }

    @Test
    public void statsAggregatePerChannelInNameOrder() {
        Rendezvous rendezvous = new Rendezvous();
        rendezvous.publish("teamId", "1", "a");
        rendezvous.publish("teamId", "0", "b");
        rendezvous.publish("another", "0", "c");

        List<String> channels = rendezvous.stats().stream().map(RendezvousStat::channel).toList();
        // 按通道名字典序而不是注册顺序：报告要能跨轮次对比，顺序不能随"谁先发布"变化。
        assertEquals(List.of("another", "teamId"), channels);

        RendezvousStat team = rendezvous.stats().stream()
                .filter(stat -> stat.channel().equals("teamId")).findFirst().orElseThrow();
        assertEquals("同一通道的多个 key 聚合到一行", 2, team.published());
        assertEquals(0, team.taken());
        assertTrue(team.healthy());
    }

    @Test
    public void resetClearsCountersButKeepsQueuedValues() throws Exception {
        Rendezvous rendezvous = new Rendezvous();
        rendezvous.publish("teamId", "0", "101");
        rendezvous.take("teamId", "1", 10);   // 制造一次等超时
        rendezvous.resetCounters();

        RendezvousStat stat = rendezvous.stats().get(0);
        assertEquals("计数必须归零（--sweep 多档位共用同一份编排，不归零会把三档累加）",
                0, stat.published());
        assertEquals(0, stat.taken());
        assertEquals(0, stat.waitedOut());
        // 队列<b>不</b>清是刻意的：清队列会让"上一档遗留的值"变成"下一档的假成功"，
        // 那比计数偏大危险得多（前者只是读错数，后者是假的干净）。
        assertEquals("101", rendezvous.take("teamId", "0", 1000));
    }

    @Test
    public void backlogExposesPerKeyDepth() {
        Rendezvous rendezvous = new Rendezvous();
        rendezvous.publish("teamId", "0", "101");
        rendezvous.publish("teamId", "0", "102");
        rendezvous.publish("teamId", "3", "103");

        // 积压是"发布了但没人取"的现场：它不进判定（判定只看 waitedOut），
        // 但排查"为什么有一组没配上对"时要知道值到底堆在哪一组。
        assertEquals("{teamId={0=2, 3=1}}", rendezvous.backlog().toString());
    }
}
