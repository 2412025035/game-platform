package com.zyd.game.engine.transport.kcp.internal;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import org.junit.Before;
import org.junit.Test;

/**
 * KCP 移植层的验收：<b>可靠、有序、分片、重传</b>，全部在“模拟链路”上跑。
 *
 * <h2>为什么用模拟链路而不是真 socket</h2>
 * 这里要验的是<b>协议行为</b>（丢包/乱序/重复下仍然按序送达），而真实回环几乎不丢包 ——
 * 用真 socket 测这些等于“测了但没测到”。模拟链路把时间也变成可控的（每 tick 10ms），
 * 所以“等 200ms 重传”这种断言不需要真的睡 200ms。
 *
 * <p>
 * <b>不覆盖</b>：真实网络（MTU/分片/时钟跳变）、引擎集成（认领/会话/EventLoop 投递）——
 * 后者由 {@code KcpTransportRoundTripTest} 覆盖。
 *
 * <p>
 * <b>敏感性验证（1:1，改 KCP 核心后照做）</b>：
 * <ul>
 * <li>把 {@link Kcp#flush()} 里“超时重传”那一段删掉 → {@code retransmitsAfterTheFirstCopyIsDropped}
 * 与 {@code deliversEveryMessageInOrderDespite20PercentLoss} 失败（丢掉的包永远不补）；</li>
 * <li>把 {@link Kcp#parseData} 的“按 sn 插入 rcvBuf”改成直接入队 → 乱序用例失败；</li>
 * <li>把 {@link Kcp#recv} 的“按 frg 合并分段”改成只取一段 → 分片用例失败。</li>
 * </ul>
 */
public class KcpTest {

    private static final int CONV = 0x5A5A1234;

    /** 单 tick 的毫秒数；与 {@code nodelay(1, 10, ...)} 的刷新间隔一致。 */
    private static final int TICK_MS = 10;

    private Kcp a;
    private Kcp b;
    private final List<byte[]> aToB = new ArrayList<byte[]>();
    private final List<byte[]> bToA = new ArrayList<byte[]>();
    private Random random;
    private int now = 1;

    @Before
    public void setUp() {
        random = new Random(20261017L);
        a = newConnection();
        b = newConnection();
    }

    private Kcp newConnection() {
        Kcp kcp = new Kcp(CONV);
        kcp.nodelay(1, TICK_MS, 2, 1);
        kcp.setMtu(1400);
        return kcp;
    }

    // ------------------------------------------------------------------ 用例

    /** 20% 丢包 + 双向：每一条消息都必须按原顺序、原样送达。 */
    @Test
    public void deliversEveryMessageInOrderDespite20PercentLoss() {
        a.setOutput((data, offset, length, kcp) ->
                aToB.add(Arrays.copyOfRange(data, offset, offset + length)));
        b.setOutput((data, offset, length, kcp) ->
                bToA.add(Arrays.copyOfRange(data, offset, offset + length)));

        int count = 200;
        List<byte[]> expected = new ArrayList<byte[]>();
        Random payloads = new Random(7L);
        for (int i = 0; i < count; i++) {
            byte[] payload = new byte[1 + payloads.nextInt(600)];
            payloads.nextBytes(payload);
            expected.add(payload);
            assertEquals("send 必须接收整条消息", payload.length, a.send(payload, 0, payload.length));
        }

        List<byte[]> received = new ArrayList<byte[]>();
        for (int i = 0; i < 5000 && received.size() < count; i++) {
            tick(0.20);
            received.addAll(drain(b));
        }

        assertEquals("20% 丢包下必须全部送达（可靠）", count, received.size());
        for (int i = 0; i < count; i++) {
            assertArrayEquals("第 " + i + " 条必须一致且顺序不变（有序）", expected.get(i), received.get(i));
        }
        assertTrue("全部确认后发送缓冲必须清空，实际 waitSnd=" + a.waitSnd(), a.waitSnd() == 0);
    }

    /** 第一个数据报整包丢掉：超时重传必须把它补回来。 */
    @Test
    public void retransmitsAfterTheFirstCopyIsDropped() {
        a.setOutput((data, offset, length, kcp) ->
                aToB.add(Arrays.copyOfRange(data, offset, offset + length)));
        b.setOutput((data, offset, length, kcp) ->
                bToA.add(Arrays.copyOfRange(data, offset, offset + length)));

        byte[] payload = "hello-kcp".getBytes(StandardCharsets.UTF_8);
        a.send(payload, 0, payload.length);

        // 第一轮全丢（连 ACK 也丢）—— 这正是“真丢包”最坏的形态
        tick(1.0);
        assertTrue("第一轮全丢时不应该有消息送达", drain(b).isEmpty());

        List<byte[]> received = new ArrayList<byte[]>();
        for (int i = 0; i < 200 && received.isEmpty(); i++) {
            tick(0.0);
            received.addAll(drain(b));
        }
        assertEquals("超时重传必须把丢掉的消息补回来", 1, received.size());
        assertArrayEquals(payload, received.get(0));
    }

    /** 大消息会被切成多个分段，接收端必须<b>合并成一条消息</b>（消息边界不能丢）。 */
    @Test
    public void fragmentsALargeMessageAndPreservesItsBoundary() {
        a.setOutput((data, offset, length, kcp) ->
                aToB.add(Arrays.copyOfRange(data, offset, offset + length)));
        b.setOutput((data, offset, length, kcp) ->
                bToA.add(Arrays.copyOfRange(data, offset, offset + length)));

        byte[] payload = new byte[5000];
        new Random(99L).nextBytes(payload);
        a.send(payload, 0, payload.length);

        // 还没送达（recv 返回负数）
        assertTrue(b.recv(new byte[6000], 0, 6000) < 0);

        List<byte[]> received = new ArrayList<byte[]>();
        for (int i = 0; i < 200 && received.isEmpty(); i++) {
            tick(0.0);
            received.addAll(drain(b));
        }
        assertEquals("一个 send = 一个消息（不能拆成 4 条）", 1, received.size());
        assertArrayEquals("合并后的内容必须逐字节一致", payload, received.get(0));
    }

    /** 乱序 + 重复送达：接收端按 sn 缓存、按序交付。 */
    @Test
    public void deliversInOrderWhenDatagramsArriveOutOfOrderAndDuplicated() {
        // 小 MTU：让 20 条消息真的落进多个数据报（默认 1400 会把它们全写入一个，
        // 那样“倒序送达”无从谈起，用例的前提断言会直接失败 —— 实测踩到）。
        a.setMtu(200);
        b.setMtu(200);
        a.setOutput((data, offset, length, kcp) ->
                aToB.add(Arrays.copyOfRange(data, offset, offset + length)));
        b.setOutput((data, offset, length, kcp) ->
                bToA.add(Arrays.copyOfRange(data, offset, offset + length)));

        int count = 20;
        List<byte[]> expected = new ArrayList<byte[]>();
        for (int i = 0; i < count; i++) {
            byte[] payload = ("message-" + i).getBytes(StandardCharsets.UTF_8);
            expected.add(payload);
            a.send(payload, 0, payload.length);
        }

        now += TICK_MS;
        a.update(now);
        assertTrue("前提：第一轮必须真的发出了多个数据报", aToB.size() >= 2);

        // 倒序 + 每条重复两次
        List<byte[]> reversed = new ArrayList<byte[]>(aToB);
        Collections.reverse(reversed);
        aToB.clear();
        b.update(now);
        for (byte[] datagram : reversed) {
            b.input(datagram, 0, datagram.length);
            b.input(datagram, 0, datagram.length);
        }
        b.flush();

        List<byte[]> received = new ArrayList<byte[]>(drain(b));
        for (int i = 0; i < 200 && received.size() < count; i++) {
            tick(0.0);
            received.addAll(drain(b));
        }
        assertEquals(count, received.size());
        for (int i = 0; i < count; i++) {
            assertArrayEquals("乱序到达后仍必须按发送顺序交付", expected.get(i), received.get(i));
        }
    }

    /** conv 不匹配的数据报必须被拒绝（一个端点上有多个连接，不能喂错连接）。 */
    @Test
    public void rejectsADatagramFromAnotherConversation() {
        byte[] bogus = new byte[Kcp.OVERHEAD];
        assertEquals("conv=0 不是本连接的 conv", -1, b.input(bogus, 0, bogus.length));
    }

    /** 截断的数据报：太短 / 长度字段越界，都必须返回负数而不是抛异常。 */
    @Test
    public void rejectsTruncatedDatagramsWithoutThrowing() {
        assertEquals(-1, b.input(new byte[10], 0, 10));

        byte[] headerOnly = new byte[Kcp.OVERHEAD];
        writeInt(headerOnly, 0, CONV);
        headerOnly[4] = (byte) Kcp.CMD_PUSH;
        writeInt(headerOnly, 20, 100); // 声明 100 字节负载，实际 0
        assertEquals(-2, b.input(headerOnly, 0, headerOnly.length));
    }

    /** {@code check} 必须给出“不超过一个刷新间隔”的下一次调用时间。 */
    @Test
    public void checkNeverAsksToWaitLongerThanOneInterval() {
        a.update(now);
        int next = a.check(now);
        assertTrue("check 必须返回 >= now 的时间点，实际=" + next, Kcp.diff(next, now) >= 0);
        assertTrue("check 不能要求等待超过一个 interval（" + a.interval() + "ms），实际="
                + Kcp.diff(next, now), Kcp.diff(next, now) <= a.interval());
    }

    // ------------------------------------------------------------------ 模拟链路

    /**
     * 推进一个 tick：两边各自 update（触发 flush），再把队列里的数据报按 {@code loss} 概率送达。
     */
    private void tick(double loss) {
        now += TICK_MS;
        a.update(now);
        b.update(now);
        deliver(aToB, b, loss);
        deliver(bToA, a, loss);
    }

    private void deliver(List<byte[]> queue, Kcp target, double loss) {
        for (byte[] datagram : queue) {
            if (loss <= 0 || random.nextDouble() >= loss) {
                target.input(datagram, 0, datagram.length);
            }
        }
        queue.clear();
        // 立刻回 ACK（真实实现里由下一个 tick 的 update 做，这里让模拟更紧凑）
        target.flush();
    }

    private static List<byte[]> drain(Kcp kcp) {
        List<byte[]> out = new ArrayList<byte[]>();
        byte[] buffer = new byte[64 * 1024];
        while (true) {
            int length = kcp.recv(buffer, 0, buffer.length);
            if (length < 0) {
                return out;
            }
            out.add(Arrays.copyOf(buffer, length));
        }
    }

    private static void writeInt(byte[] target, int offset, int value) {
        target[offset] = (byte) value;
        target[offset + 1] = (byte) (value >>> 8);
        target[offset + 2] = (byte) (value >>> 16);
        target[offset + 3] = (byte) (value >>> 24);
    }
}
