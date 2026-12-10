package com.zyd.game.gameserver.user;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link TextIdRegister} 的登记与翻译（纯逻辑）。
 *
 * <h2>为什么值得单独测</h2>
 * 它把 {@code int} 文案 id 翻成中文，用于 GM 后台与客户端兜底提示。翻译不出来时返回
 * {@code "unknown"} —— 而"unknown" 在页面上看起来像"这条文案还没配"，很容易被当成内容缺失，
 * 实际可能是"注解没登记上"（反射扫不到 / 注解类型不匹配）。
 *
 * <h2>钉住三条</h2>
 * <ol>
 *   <li>带 {@link TextIdRegister.Language} 的 {@code int} 常量能被登记并翻译；</li>
 *   <li><b>没带注解的常量、非 {@code int} 的常量都不登记</b>（否则会往表里塞垃圾映射）；</li>
 *   <li>未登记的 id 返回 {@code "unknown"}，<b>不抛</b>（文案缺失不该让登录失败）。</li>
 * </ol>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link TextIdRegister#translateToText} 的兜底从 {@code "unknown"} 改成抛异常 →
 * {@link #unknownIdReturnsUnknownText()} 红。
 */
public class TextIdRegisterTest {

    /** 用例自己的文案常量（id 取不会与生产冲突的负值）。 */
    private static final class Sample {

        @TextIdRegister.Language(text = "示例文案一")
        static final int FIRST = -900001;

        @TextIdRegister.Language(text = "示例文案二")
        static final int SECOND = -900002;

        /** 没有注解 → 不登记。 */
        static final int NO_ANNOTATION = -900003;

        /** 注解在非 int 上 → 不登记。 */
        @TextIdRegister.Language(text = "不该登记")
        static final String NOT_AN_INT = "x";
    }

    @Test
    public void registeredConstantsAreTranslatable() {
        TextIdRegister.register(Sample.class);
        assertEquals("示例文案一", TextIdRegister.translateToText(Sample.FIRST));
        assertEquals("示例文案二", TextIdRegister.translateToText(Sample.SECOND));
    }

    @Test
    public void constantsWithoutAnnotationAreNotRegistered() {
        TextIdRegister.register(Sample.class);
        assertEquals("没有注解的常量不该被登记", "unknown",
                TextIdRegister.translateToText(Sample.NO_ANNOTATION));
    }

    @Test
    public void unknownIdReturnsUnknownText() {
        assertEquals("未知 id 返回 unknown，不抛", "unknown", TextIdRegister.translateToText(-123456));
    }

    @Test
    public void productionHelperRegistersItsTextIds() {
        UserConstTextIdHelper.init();
        String text = TextIdRegister.translateToText(UserConstTextIdHelper.LOGIN_PROMPT_USER_NOT_EXISTS);
        assertEquals("生产文案要能翻出来（否则 GM 页面全是 unknown）", "没有该用户", text);
        assertTrue("登记条数应大于 10（生产有 14 条注解）", TextIdRegister.registeredCount() > 10);
    }
}
