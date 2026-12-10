package com.zyd.game.gameserver.zone.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * {@link ZoneUserIdCodec} 的口径（纯逻辑）。
 *
 * <h2>为什么值得单独测</h2>
 * 这个编码是「玩家 id 到哪个库」的唯一输入。两类错误都不会抛异常、只会产生错数据：
 * <ul>
 *   <li><b>序号溢出静默进位</b>：一个用满的区把号发到下一个区的号段，两个区的玩家 id 混在一起；</li>
 *   <li><b>反解口径不一致</b>：{@code seq = 0} 的非法 id 被解成「上一个区的最后一个号」。</li>
 * </ul>
 * 另外「人眼可读」和「客户端 {@code Number} 不丢精度」这两条目标，也必须用边界值钉住。
 *
 * <h2>敏感性（1:1）</h2>
 * 去掉 {@code encode} 里的 {@code seq > MAX_SEQ_PER_ZONE} 校验 →
 * {@link #sequenceOverflowIsRejectedInsteadOfBleedingIntoTheNextZone()} 红：
 * 此时 {@code encode(7, 10_000_000)} 会返回 {@code 80000000}，反解成「8 服第 0 号」——
 * 两个区的号段就此混在一起。
 */
public class ZoneUserIdCodecTest {

    @Test
    public void encodesAndDecodesRoundTrip() {
        long userId = ZoneUserIdCodec.encode(7, 123);

        assertEquals("7 服第 123 号 = 70000123（人眼可读）", 70_000_123L, userId);
        assertEquals(7, ZoneUserIdCodec.originZoneIdOf(userId));
        assertEquals(123L, ZoneUserIdCodec.seqOf(userId));
    }

    @Test
    public void thousandthZoneStillFitsInJsSafeInteger() {
        long userId = ZoneUserIdCodec.encode(1000, 123);

        assertEquals(10_000_000_123L, userId);
        assertTrue("远小于 2^53-1", userId < 9_007_199_254_740_991L);
        assertEquals(1000, ZoneUserIdCodec.originZoneIdOf(userId));
    }

    @Test
    public void boundarySequencesAreAccepted() {
        assertEquals(70_000_001L, ZoneUserIdCodec.encode(7, 1));
        assertEquals(79_999_999L, ZoneUserIdCodec.encode(7, ZoneUserIdCodec.MAX_SEQ_PER_ZONE));
        assertEquals(ZoneUserIdCodec.MAX_SEQ_PER_ZONE, ZoneUserIdCodec.seqOf(79_999_999L));
        assertEquals(70_000_001L, ZoneUserIdCodec.minUserIdOf(7));
    }

    @Test
    public void sequenceOverflowIsRejectedInsteadOfBleedingIntoTheNextZone() {
        assertRejected(() -> ZoneUserIdCodec.encode(7, 0), "seq=0");
        assertRejected(() -> ZoneUserIdCodec.encode(7, -1), "seq 为负");
        assertRejected(() -> ZoneUserIdCodec.encode(7, ZoneUserIdCodec.MAX_SEQ_PER_ZONE + 1), "seq 越界必须抛");
        // 若静默进位：8 * 10_000_000 + 1 = 80000001，会被解成「8 服第 1 号」
        assertRejected(() -> ZoneUserIdCodec.encode(7, 10_000_000L), "满段后必须抛，不能串到 8 服");
    }

    @Test
    public void zoneIdRangeIsEnforced() {
        assertRejected(() -> ZoneUserIdCodec.encode(0, 1), "区号 0");
        assertRejected(() -> ZoneUserIdCodec.encode(-1, 1), "负区号");
        assertRejected(() -> ZoneUserIdCodec.encode(ZoneUserIdCodec.MAX_ZONE_ID + 1, 1), "区号超上限");

        long maxUserId = ZoneUserIdCodec.encode(ZoneUserIdCodec.MAX_ZONE_ID, ZoneUserIdCodec.MAX_SEQ_PER_ZONE);
        assertTrue("上限区号 + 上限序号仍须落在 JS 安全整数内：" + maxUserId,
                maxUserId <= 9_007_199_254_740_991L);
        assertEquals(ZoneUserIdCodec.MAX_ZONE_ID, ZoneUserIdCodec.originZoneIdOf(maxUserId));
    }

    @Test
    public void malformedUserIdsAreRejected() {
        assertRejected(() -> ZoneUserIdCodec.originZoneIdOf(0), "0");
        assertRejected(() -> ZoneUserIdCodec.originZoneIdOf(-1), "负数");
        assertRejected(() -> ZoneUserIdCodec.originZoneIdOf(10_000_000L), "seq=0 不是合法编码");
        assertRejected(() -> ZoneUserIdCodec.originZoneIdOf(20_000_000L), "seq=0 不是合法编码");
        assertRejected(() -> ZoneUserIdCodec.seqOf(10_000_000L), "seqOf 也要校验");
        assertRejected(() -> ZoneUserIdCodec.originZoneIdOf(
                (long) (ZoneUserIdCodec.MAX_ZONE_ID + 1) * ZoneUserIdCodec.ZONE_STRIDE + 1L), "区号超上限");
    }

    private static void assertRejected(Runnable action, String why) {
        try {
            action.run();
            fail("应当抛 IllegalArgumentException：" + why);
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要能定位：" + expected.getMessage(), expected.getMessage().contains("ZoneUserIdCodec"));
        }
    }
}
