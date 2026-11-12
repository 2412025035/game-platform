package com.zyd.game.misc.consts;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * 三个常量类自身的形状守卫（纯逻辑，不需要库、不需要借来的构件）。
 *
 * <h2>为什么值得单独测</h2>
 * 这些值的"抄错"不会让编译失败，只会让运行时静默地读不到（配置落到默认值、计数写到另一个键）。
 * {@code mainserver} 里的 {@code BorrowedConstantParityTest} 用反射比对"与借来版一致"，
 * 但那条用例会随借来构件一起删掉。本类不依赖借来构件，所以它是<b>长期守卫</b>：
 * <ul>
 *   <li>键名/前缀不允许为空、不允许前后带空白（带空白是复制粘贴最常见的残留）；</li>
 *   <li>同一个类里不允许出现重复的值（重复 = 两处写同一个键，必有一处是抄错的）；</li>
 *   <li>不允许出现 {@code null}。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code CommonConfigKeys.GAME_ID} 的键改成 {@code "gameId "}（尾部多一个空格）→
 * {@link #commonConfigKeysAreWellFormed()} 失败；改回即绿。
 */
public class ConstsShapeTest {

    @Test
    public void commonConfigKeysAreWellFormed() throws Exception {
        List<String> values = new ArrayList<String>();
        for (Field field : CommonConfigKeys.class.getDeclaredFields()) {
            if (!isPublicConstant(field) || field.getType() != CommonConfigKeys.CommonConfigKey.class) {
                continue;
            }
            Object configKey = field.get(null);
            assertNotNull("<CommonConfigKeys>." + field.getName() + " 不能为 null", configKey);
            String value = (String) configKey.getClass().getMethod("getKey").invoke(configKey);
            assertWellFormed("<CommonConfigKeys>." + field.getName(), value);
            values.add(value);
        }
        assertTrue("<CommonConfigKeys> 一个键都没有，测试本身失效", values.size() > 0);
        assertNoDuplicate("<CommonConfigKeys>", values);
    }

    @Test
    public void exprBuilderKeysAreWellFormed() throws Exception {
        assertStringConstantsWellFormed(ExprBuilderKeys.class);
    }

    @Test
    public void redisNamesAreWellFormed() throws Exception {
        assertStringConstantsWellFormed(com.zyd.game.misc.key.RedisNames.class);
    }

    @Test
    public void counterKeyPrefixesAreWellFormed() throws Exception {
        List<String> values = new ArrayList<String>();
        for (Field field : com.zyd.game.misc.key.CounterKeys.class.getDeclaredFields()) {
            if (!isPublicConstant(field) || field.getType() != com.zyd.game.misc.key.KeyBuilder.class) {
                continue;
            }
            Object builder = field.get(null);
            String prefix = (String) builder.getClass().getMethod("key").invoke(builder);
            assertWellFormed("<CounterKeys>." + field.getName(), prefix);
            values.add(prefix);
        }
        assertTrue("<CounterKeys> 一个前缀都没有，测试本身失效", values.size() > 0);
        assertNoDuplicate("<CounterKeys>", values);
    }

    private static void assertStringConstantsWellFormed(Class<?> type) throws Exception {
        List<String> values = new ArrayList<String>();
        for (Field field : type.getDeclaredFields()) {
            if (!isPublicConstant(field) || field.getType() != String.class) {
                continue;
            }
            String value = (String) field.get(null);
            assertWellFormed("<" + type.getSimpleName() + ">." + field.getName(), value);
            values.add(value);
        }
        assertTrue("<" + type.getSimpleName() + "> 一个常量都没有，测试本身失效", values.size() > 0);
        assertNoDuplicate("<" + type.getSimpleName() + ">", values);
    }

    private static boolean isPublicConstant(Field field) {
        int modifiers = field.getModifiers();
        return Modifier.isPublic(modifiers) && Modifier.isStatic(modifiers) && Modifier.isFinal(modifiers);
    }

    private static void assertWellFormed(String label, String value) {
        assertNotNull(label + " 不能为 null", value);
        assertEquals(label + " 不允许前后带空白（复制粘贴残留会让键名对不上）", value.trim(), value);
        assertTrue(label + " 不允许为空", value.length() > 0);
    }

    private static void assertNoDuplicate(String label, List<String> values) {
        List<String> seen = new ArrayList<String>();
        for (String value : values) {
            assertTrue(label + " 里出现了重复的值「" + value + "」—— 两处指向同一个键，必有一处抄错", !seen.contains(value));
            seen.add(value);
        }
    }
}
