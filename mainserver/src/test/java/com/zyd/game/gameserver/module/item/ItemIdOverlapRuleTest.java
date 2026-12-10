package com.zyd.game.gameserver.module.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.config.problem.ConfigProblem;
import com.zyd.game.misc.item.ItemType;

/**
 * <b>「同一物品类型下 id 不重叠」这条规则</b>：能一次报全、能指出是哪两张表撞了、
 * 以及规则引用了没装载的表时是<b>装配错误</b>而不是数据问题。
 *
 * <p>今天生产数据上它恒真（currency 是 CURRENCY、stuff 是 PROP，类型不同），
 * 所以用例<b>注入一份来源列表</b>（两张都提供 {@code PROP}），让这条分支真的被跑到 ——
 * 否则等 {@code prop} 迁入时才发现规则写错了。
 */
public class ItemIdOverlapRuleTest {

    /** 只取「类型 + 表名」的来源（本规则不需要 rowOf / idOf / defineOf）。 */
    private static JsonlItemCatalog.Source source(ItemType type, String tableName) {
        return new JsonlItemCatalog.Source(type, tableName, id -> null, row -> 0L, row -> null);
    }

    private static Map<String, List<Long>> ids(String table, Long... ids) {
        Map<String, List<Long>> map = new LinkedHashMap<>();
        map.put(table, List.of(ids));
        return map;
    }

    @Test
    public void 当前两张表类型不同因此恒真() {
        Map<String, List<Long>> idsByTable = new LinkedHashMap<>();
        idsByTable.put(ItemConfigTables.CURRENCY, List.of(1101001L, 1101002L));
        idsByTable.put(ItemConfigTables.STUFF, List.of(2500001L, 2500002L));

        List<ConfigProblem> problems = ItemIdOverlapRule.checkIdsByTable(
                idsByTable, JsonlItemCatalog.SOURCES);

        assertTrue(problems.toString(), problems.isEmpty());
    }

    @Test
    public void 同一类型下两张表的id重叠会被报出来() {
        Map<String, List<Long>> idsByTable = new LinkedHashMap<>();
        idsByTable.put("stuff", List.of(2500001L, 2500002L));
        idsByTable.put("prop", List.of(2500002L, 2500003L));

        List<ConfigProblem> problems = ItemIdOverlapRule.checkIdsByTable(idsByTable,
                List.of(source(ItemType.PROP, "stuff"), source(ItemType.PROP, "prop")));

        assertEquals("只该报重叠的那一个 id", 1, problems.size());
        String text = problems.get(0).format();
        assertTrue("要指出是哪张表与哪张表撞了：" + text,
                text.contains("stuff") && text.contains("prop"));
        assertTrue("要指出具体的 id：" + text, text.contains("2500002"));
    }

    @Test
    public void 不同表不同id不会误报() {
        Map<String, List<Long>> idsByTable = new LinkedHashMap<>();
        idsByTable.put("stuff", List.of(2500001L, 2500002L));

        List<ConfigProblem> problems = ItemIdOverlapRule.checkIdsByTable(idsByTable,
                List.of(source(ItemType.PROP, "stuff")));

        assertTrue(problems.toString(), problems.isEmpty());
    }

    @Test
    public void 规则引用没装载的表是装配错误而不是数据问题() {
        try {
            ItemIdOverlapRule.checkIdsByTable(ids("currency", 1101001L),
                    List.of(source(ItemType.PROP, "stuff")));
            fail("规则引用了没装载的表时必须立刻抛：那是登记漏了表，不是数据有问题");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("stuff"));
            assertTrue("消息要指出该去哪里补登记：" + e.getMessage(),
                    e.getMessage().contains("ItemConfigTables"));
        }
    }
}
