package com.zyd.game.base.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

/**
 * {@link Preconditions} 的验收：异常类型、消息文本、以及模板替换的边界。
 *
 * <p>
 * 注意不要用 {@code Assert.assertThrows}（JUnit 4.13 才有，本仓库钉的是 4.12）。
 */
public class PreconditionsTest {

    @Test
    public void checkArgumentShouldThrowIllegalArgumentWhenFalse() {
        try {
            Preconditions.checkArgument(false);
            fail("条件为 false 时必须抛异常");
        } catch (IllegalArgumentException expected) {
            assertNull("无消息重载不应生成消息", expected.getMessage());
        }
    }

    @Test
    public void checkArgumentShouldDoNothingWhenTrue() {
        Preconditions.checkArgument(true);
        Preconditions.checkArgument(true, "不该出现");
        Preconditions.checkArgument(true, "不该出现 %s", 1);
    }

    @Test
    public void messageOverloadShouldKeepTheConditionText() {
        try {
            Preconditions.checkArgument(0 > 1, "0 > 1");
            fail("条件为 false 时必须抛异常");
        } catch (IllegalArgumentException expected) {
            // 消息必须保持「条件原文」的形状：压测端靠这个形状把「框架前置校验」
            // 从「用户参数写错」里分出来（见 CliFailure.looksLikeFrameworkPrecondition）。
            assertEquals("0 > 1", expected.getMessage());
        }
    }

    @Test
    public void templateShouldSubstitutePlaceholdersInOrder() {
        try {
            Preconditions.checkArgument(false, "窗口 %s 大于可用 actor 数 %s", 512, 64);
            fail("必须抛异常");
        } catch (IllegalArgumentException expected) {
            assertEquals("窗口 512 大于可用 actor 数 64", expected.getMessage());
        }
    }

    @Test
    public void templateShouldAppendLeftoverArguments() {
        try {
            Preconditions.checkArgument(false, "只有一个占位符 %s", 1, 2, 3);
            fail("必须抛异常");
        } catch (IllegalArgumentException expected) {
            assertEquals("只有一个占位符 1 [2, 3]", expected.getMessage());
        }
    }

    /**
     * 消息里含 {@code %} 时不能被当成格式说明符 —— 这正是刻意不用
     * {@link String#format(String, Object...)} 的原因。
     */
    @Test
    public void percentSignInMessageShouldNotBeInterpretedAsFormat() {
        try {
            Preconditions.checkArgument(false, "占用率 90% 超过阈值");
            fail("必须抛异常");
        } catch (IllegalArgumentException expected) {
            assertEquals("占用率 90% 超过阈值", expected.getMessage());
        }
    }

    @Test
    public void checkNotNullShouldReturnTheSameReference() {
        Object value = new Object();
        assertSame(value, Preconditions.checkNotNull(value));
        assertSame(value, Preconditions.checkNotNull(value, "不该出现"));
        assertSame(value, Preconditions.checkNotNull(value, "不该出现 %s", 1));
    }

    @Test
    public void checkNotNullShouldThrowNullPointerWhenNull() {
        try {
            Preconditions.checkNotNull(null);
            fail("null 必须抛异常");
        } catch (NullPointerException expected) {
            assertNull(expected.getMessage());
        }
        try {
            Preconditions.checkNotNull(null, "actorId 不能为空");
            fail("null 必须抛异常");
        } catch (NullPointerException expected) {
            assertEquals("actorId 不能为空", expected.getMessage());
        }
        try {
            Preconditions.checkNotNull(null, "actorId=%s 未注册", "u_1");
            fail("null 必须抛异常");
        } catch (NullPointerException expected) {
            assertEquals("actorId=u_1 未注册", expected.getMessage());
        }
    }
}
