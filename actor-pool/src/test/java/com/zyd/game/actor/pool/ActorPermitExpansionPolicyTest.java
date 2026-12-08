package com.zyd.game.actor.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * <b>扩容策略的取值表</b>：步长、上限、以及"到顶就别再动"。
 *
 * <h2>为什么把步长钉在用例里</h2>
 * 扩容是<b>改运行态</b>的动作。步长写错的两个方向都不会被别的用例发现：
 * 一次扩太多会把窗口一口吃掉（别的模块随即被饿死），扩太少则永远追不上（
 * 每个上报周期只动一次，60 秒一步，追不上高峰就等于没这个功能）。
 * 所以这里把 {@code 64 -> 96 -> 144 -> 216 -> 324 -> 486 -> ...} 这条链的前几步写死。
 */
public class ActorPermitExpansionPolicyTest {

    @Test
    public void noneNeverGrows() {
        ActorPermitExpansionPolicy none = ActorPermitExpansionPolicy.none();
        assertFalse("none 必须不扩容（否则默认行为就变了）", none.enabled());
        assertEquals(0, none.maxPermits());
        assertEquals("策略关闭时原样返回", 64, none.nextPermit(64));
    }

    @Test
    public void growsByFiftyPercentAndNeverShrinks() {
        ActorPermitExpansionPolicy policy = ActorPermitExpansionPolicy.of(10_000);
        assertEquals("小额度的步长至少 +1", 64 + 32, policy.nextPermit(64));
        assertEquals(96 + 48, policy.nextPermit(96));
        assertEquals("1 的时候 /2 是 0，必须至少 +1 才动得起来", 2, policy.nextPermit(1));
    }

    @Test
    public void stopsExactlyAtTheDeclaredCap() {
        ActorPermitExpansionPolicy policy = ActorPermitExpansionPolicy.of(150);
        assertEquals("64->96", 96, policy.nextPermit(64));
        assertEquals("96->144", 144, policy.nextPermit(96));
        assertEquals("144 再 +72 会超上限，必须夹到 150", 150, policy.nextPermit(144));
        assertEquals("到顶后原样返回（否则会被误报成又扩了一次）", 150, policy.nextPermit(150));
        assertEquals("超过上限的入参也不能被「扩」回去", 200, policy.nextPermit(200));
    }

    @Test
    public void invalidCapsFailLoudly() {
        assertRejected(0, "0 上限会让策略形同虚设却仍被当成启用");
        assertRejected(-1, "负数");
        assertRejected(100_001, "超过硬顶");
    }

    @Test
    public void noneIsASingleton() {
        assertSame("避免两种「不扩容」并存", ActorPermitExpansionPolicy.none(), ActorPermitExpansionPolicy.none());
        assertTrue(ActorPermitExpansionPolicy.of(8).toString().contains("maxPermits=8"));
    }

    private static void assertRejected(int maxPermits, String why) {
        try {
            ActorPermitExpansionPolicy.of(maxPermits);
            fail("必须拒绝：" + why);
        } catch (IllegalArgumentException expected) {
            assertTrue("报错要说明是哪个参数：" + expected.getMessage(),
                    expected.getMessage().contains("maxPermits"));
        }
    }
}
