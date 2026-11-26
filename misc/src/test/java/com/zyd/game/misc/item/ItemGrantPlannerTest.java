package com.zyd.game.misc.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * 发放计算的边界：上限、溢出、负数欠款、停用、折算余数。
 *
 * <p>这些分支决定「玩家领到多少、少的部分去哪了」，平时不发声 ——
 * 只有到上限那一刻才生效。所以每条策略都要有用例，不能只测「没到上限」的正常路径。
 *
 * <p><b>JUnit 4.12</b>（本模块的测试依赖，父 pom 统一下发）：没有 {@code assertThrows}，
 * 期望异常用「try + fail」写法。
 */
public class ItemGrantPlannerTest {

    private static final ItemType TYPE = ItemType.PROP;

    @Test
    public void grantsAllWhenNoLimit() {
        ItemDefine define = ItemDefine.unlimited(TYPE, 1);

        ItemGrantPlan plan = ItemGrantPlanner.plan(define, 999_999L, 100L);

        assertEquals(100L, plan.granted());
        assertEquals(0L, plan.overflow());
        assertFalse(plan.hasOverflow());
    }

    @Test
    public void grantsUpToCapAndReportsOverflow() {
        ItemDefine define = define(100L, ItemOverflowRule.CLAMP);

        ItemGrantPlan plan = ItemGrantPlanner.plan(define, 80L, 50L);

        assertEquals("剩余空间只有 20", 20L, plan.granted());
        assertEquals("应发 50、实发 20 → 溢出 30", 30L, plan.overflow());
        assertEquals(ItemOverflowPolicy.CLAMP, plan.policy());
        assertNull("clamp 不做折算", plan.converted());
        assertEquals(0L, plan.mailed());
    }

    @Test
    public void treatsAlreadyOverCapAsZeroRoomWithoutError() {
        // 并发多发、或策划调低了上限之后，读到的持有量可能已经超过上限。
        // 这时必须能继续发放（实发 0、全部溢出），而不是抛异常 —— 抛了就是线上事故。
        ItemDefine define = define(100L, ItemOverflowRule.CLAMP);

        ItemGrantPlan plan = ItemGrantPlanner.plan(define, 130L, 10L);

        assertEquals(0L, plan.granted());
        assertEquals(10L, plan.overflow());
    }

    @Test
    public void debtAllowsGrantingBeyondCapSize() {
        // 欠款（负数）时，剩余空间 = 上限 - 负数，比上限还大：先还债再计入持有。
        ItemDefine define = define(100L, ItemOverflowRule.CLAMP);

        ItemGrantPlan plan = ItemGrantPlanner.plan(define, -50L, 100L);

        assertEquals("欠 50、上限 100 → 可以领 100", 100L, plan.granted());
        assertEquals(0L, plan.overflow());
    }

    @Test
    public void mailPolicyReportsOverflowToMailbox() {
        ItemDefine define = define(100L, ItemOverflowRule.MAIL);

        ItemGrantPlan plan = ItemGrantPlanner.plan(define, 90L, 50L);

        assertEquals(10L, plan.granted());
        assertEquals("溢出的 40 个必须报出「要进邮件」，由组合根去落邮件", 40L, plan.mailed());
        assertTrue(plan.hasOverflow());
    }

    @Test
    public void rejectPolicyRejectsWholeGrant() {
        ItemDefine define = define(100L, ItemOverflowRule.REJECT);

        ItemGrantPlan plan = ItemGrantPlanner.plan(define, 100L, 50L);

        assertTrue(plan.rejected());
        assertEquals("整笔拒收：一件都不发，而不是发到上限为止", 0L, plan.granted());
        assertEquals(50L, plan.overflow());
        assertNotNull(plan.rejectReason());
    }

    @Test
    public void convertPolicyComputesUnitsAndRemainder() {
        ItemDefine define = new ItemDefine(TYPE, 7, 100L, true, ItemStorageMode.ROW,
                new ItemOverflowRule(ItemOverflowPolicy.CONVERT, new ItemRef(ItemType.CURRENCY, 2), 10L));

        ItemGrantPlan plan = ItemGrantPlanner.plan(define, 95L, 40L);

        assertEquals(5L, plan.granted());
        assertEquals(35L, plan.overflow());
        assertNotNull(plan.converted());
        assertEquals(ItemType.CURRENCY, plan.converted().type());
        assertEquals(2, plan.converted().defineId());
        assertEquals("35 按 10:1 折算 = 3 个", 3L, plan.converted().amount());
        assertEquals("余数 5 凑不满一份，按截断丢弃但要记录", 5L, plan.convertedRemainder());
    }

    @Test
    public void convertWithOverflowSmallerThanRatioYieldsNothingButKeepsRemainder() {
        ItemDefine define = new ItemDefine(TYPE, 8, 100L, true, ItemStorageMode.ROW,
                new ItemOverflowRule(ItemOverflowPolicy.CONVERT, new ItemRef(ItemType.CURRENCY, 2), 10L));

        ItemGrantPlan plan = ItemGrantPlanner.plan(define, 100L, 4L);

        assertNull("4 个凑不满一份，不产生折算物品", plan.converted());
        assertEquals(4L, plan.convertedRemainder());
    }

    @Test
    public void disabledDefineIsRejectedWithReason() {
        ItemDefine define = define(100L, ItemOverflowRule.CLAMP).disabled();

        ItemGrantPlan plan = ItemGrantPlanner.plan(define, 0L, 10L);

        assertTrue(plan.rejected());
        assertEquals(0L, plan.granted());
        assertTrue("实际：" + plan.rejectReason(), plan.rejectReason().contains("停用"));
    }

    @Test
    public void rejectsNonPositiveRequest() {
        ItemDefine define = define(100L, ItemOverflowRule.CLAMP);

        try {
            ItemGrantPlanner.plan(define, 0L, 0L);
            fail("应发量非正必须报错（那不是「发放 0 个」，是调用方算错了）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("应发数量"));
        }
    }

    @Test
    public void keepsRequestedEqualsGrantedPlusOverflow() {
        ItemDefine define = define(100L, ItemOverflowRule.MAIL);

        ItemGrantPlan plan = ItemGrantPlanner.plan(define, 50L, 100L);

        assertEquals(plan.requested(), plan.granted() + plan.overflow());
        assertTrue("摘要要能看出走的是哪种策略：" + plan.summary(), plan.summary().contains("mail"));
    }

    @Test
    public void rejectsOverflowPolicyOnUnlimitedDefine() {
        // 不限上限就不会溢出，配了策略等于「以为配了、其实用不上」——
        // 这种配置错误在启动期就该炸，而不是等策划问「为什么没进邮件」。
        try {
            new ItemDefine(TYPE, 9, 0L, true, ItemStorageMode.ROW, ItemOverflowRule.MAIL);
            fail("不限上限却配了溢出策略，必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("没有上限"));
        }
    }

    @Test
    public void rejectsConvertWithoutTarget() {
        try {
            new ItemOverflowRule(ItemOverflowPolicy.CONVERT, null, 10L);
            fail("convert 没有目标必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("target"));
        }
    }

    private static ItemDefine define(long cap, ItemOverflowRule rule) {
        return new ItemDefine(TYPE, 1, cap, true, ItemStorageMode.ROW, rule);
    }
}
