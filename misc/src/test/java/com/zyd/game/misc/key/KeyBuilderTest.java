package com.zyd.game.misc.key;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * {@link KeyBuilder} 的拼装语义（纯逻辑，不需要库、不需要借来的构件）。
 *
 * <h2>为什么值得单独测</h2>
 * 它拼的是 Redis 计数器键（{@code 2_dot_<身份证>}、{@code 244_<userId>}）。拼错一个分隔符或参数顺序，
 * 写入与读取就落在两个不同的键上 —— 计数看起来「归零」、排行看起来「清空」，而两条日志都不报错。
 * 所以四种入参形状（无参 / 1 参 / 2 参 / 空数组）各钉一条断言。
 *
 * <h2>与 mainserver 里那条比对用例的分工</h2>
 * 这里测<b>自有实现的语义</b>（长期有效）；{@code mainserver} 的
 * {@code BorrowedConstantParityTest} 测<b>「与借来实现一致」</b>（借来构件退出后那条用例就该删）。
 * 两条都要有：只留前者时「抄错但自洽」测不出来；只留后者时借来构件一删就没有守卫了。
 *
 * <h2>敏感性（1:1）</h2>
 * 把默认分隔符从 {@code "_"} 改成 {@code "-"} → {@link #joinsArgumentsWithDefaultSeparator()} 失败；
 * 改回即绿。
 */
public class KeyBuilderTest {

    @Test
    public void returnsPrefixWhenNoArguments() {
        KeyBuilder builder = new KeyBuilder("244");
        assertEquals("无参时返回前缀本身", "244", builder.buildKey());
        assertEquals("无参时返回前缀本身", "244", builder.buildKey(new Object[0]));
        assertEquals("key() 返回构造时算好的前缀", "244", builder.key());
    }

    @Test
    public void joinsArgumentsWithDefaultSeparator() {
        KeyBuilder builder = new KeyBuilder("2");
        assertEquals("1 个参数：前缀 + _ + 参数", "2_dot", builder.buildKey("dot"));
        assertEquals("2 个参数：前缀 + _ + 参数1 + _ + 参数2", "2_dot_123456", builder.buildKey("dot", "123456"));
        assertEquals("数字参数走 toString", "244_9527", new KeyBuilder("244").buildKey(9527));
    }

    @Test
    public void foldsConstructorArgumentsIntoPrefix() {
        assertEquals("构造入参会被折进前缀", "2_dot_123456",
                new KeyBuilder("2", new Object[] {"dot", "123456"}).key());
        assertEquals("构造入参 + buildKey 入参可以叠加", "2_dot_123456_x",
                new KeyBuilder("2", new Object[] {"dot", "123456"}).buildKey("x"));
        assertEquals("空数组等于没有入参", "2", new KeyBuilder("2", new Object[0]).key());
    }

    @Test
    public void supportsCustomSeparator() {
        assertEquals("空分隔符：参数直接粘在前缀后", "user4zone9527",
                new KeyBuilder("user4zone", null, "").buildKey(9527));
        assertEquals("自定义分隔符也用于构造入参", "a:b",
                new KeyBuilder("a", new Object[] {"b"}, ":").key());
    }
}
