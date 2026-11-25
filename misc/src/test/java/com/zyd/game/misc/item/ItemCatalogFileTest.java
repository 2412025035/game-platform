package com.zyd.game.misc.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Path;
import java.util.List;

import org.junit.Test;

/**
 * {@link ItemCatalogFile} 的解析口径：<b>能报行号、能挡重复定义、能挡写坏的 using</b>。
 *
 * <h2>为什么这些错误必须报错而不是跳过</h2>
 * 「跳过坏行继续跑」会让那个物品<b>悄悄没有上限</b>或<b>悄悄不可用</b>：
 * 前者是玩家能把上限刷爆，后者是活动发不出东西而日志只有一条 WARN。
 * 所以整份文件要么全对，要么启动失败。
 *
 * <h2>敏感性（1:1）</h2>
 * 把重复键检查去掉 → {@link #duplicateDefineIsRejected()} 红（第二次定义静默覆盖第一次）。
 */
public class ItemCatalogFileTest {

    private static final Path SOURCE = Path.of("item-catalog.conf");

    @Test
    public void parsesValidFile() {
        ItemCatalog catalog = ItemCatalogFile.parse(List.of(
                "# 注释行",
                "",
                "currency.1=0,true          # 不限上限",
                "prop.101=9999,true",
                "prop.103=0,false"), SOURCE);

        ItemDefine gold = catalog.define(ItemType.CURRENCY, 1).orElseThrow();
        assertEquals(0L, gold.maxAmount());
        assertTrue(gold.using());
        assertEquals("无上限", false, gold.limited());

        ItemDefine potion = catalog.define(ItemType.PROP, 101).orElseThrow();
        assertEquals(9999L, potion.maxAmount());
        assertTrue(potion.limited());

        ItemDefine disabled = catalog.define(ItemType.PROP, 103).orElseThrow();
        assertFalse("using=false 必须读出来（否则停用的物品照样能发）", disabled.using());

        assertFalse("没配的 id 必须查不到", catalog.define(ItemType.PROP, 999).isPresent());
    }

    @Test
    public void duplicateDefineIsRejected() {
        try {
            ItemCatalogFile.parse(List.of(
                    "prop.101=10,true",
                    "prop.101=0,true"), SOURCE);
            fail("同一物品配两行：谁生效取决于书写顺序，必须报错");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue("要给出两处行号：" + message, message.contains("第 1 行") && message.contains("第 2 行"));
            assertTrue(message.contains("重复定义"));
        }
    }

    @Test
    public void unknownTypeIsReported() {
        try {
            ItemCatalogFile.parse(List.of("item.101=10,true"), SOURCE);
            fail("未知类型必须报错（数据写坏或拼错）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("未知的物品类型"));
        }
    }

    @Test
    public void malformedValuesAreReportedTogether() {
        try {
            ItemCatalogFile.parse(List.of(
                    "currency.1=abc,true",
                    "prop.101=10,yes",
                    "prop.102=-1,true",
                    "prop.0=1,true",
                    "propx=1,true"), SOURCE);
            fail("多处错误必须一次报出来");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue(message, message.contains("5 处问题"));
            assertTrue(message, message.contains("上限不是整数"));
            assertTrue(message, message.contains("using 只能是"));
            assertTrue(message, message.contains("上限不能为负"));
            assertTrue(message, message.contains("定义 id 必须为正"));
            assertTrue(message, message.contains("不是 <type>.<id> 形式"));
        }
    }

    @Test
    public void emptyFileIsRejected() {
        try {
            ItemCatalogFile.parse(List.of("# 只有注释", ""), SOURCE);
            fail("空文件不是「没有物品」而是「路径配错了」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("没有任何定义"));
            assertTrue("要提示「确实没有物品时不要配这个 -D」：" + expected.getMessage(),
                    expected.getMessage().contains("-D"));
        }
    }

    @Test
    public void commentOnlyAfterValueIsAllowed() {
        ItemCatalog catalog = ItemCatalogFile.parse(List.of("currency.1=100,true# 行尾注释"), SOURCE);

        assertEquals(100L, catalog.define(ItemType.CURRENCY, 1).orElseThrow().maxAmount());
    }
}
