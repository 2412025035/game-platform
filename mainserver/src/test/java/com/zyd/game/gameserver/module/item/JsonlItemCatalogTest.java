package com.zyd.game.gameserver.module.item;

import com.zyd.game.gameserver.module.item.currency.CurrencyCatalog;
import com.zyd.game.gameserver.module.item.currency.CurrencyConfig;
import com.zyd.game.gameserver.module.item.stuff.StuffCatalog;
import com.zyd.game.gameserver.module.item.stuff.StuffConfig;
import com.zyd.game.config.runtime.LoadedTable;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemType;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link JsonlItemCatalog} 的用例：两类物品的定义映射、类型隔离、以及「没装载」与「查不到」的区别。
 *
 * <p>重点钉住两条容易出错的语义：
 * <ul>
 *   <li>材料的 {@code maxAmount} 是 <b>0（不限）</b>，不是「单格堆叠上限」—— 后者是背包格子怎么装，
 *       不是「一个人最多能有多少」；</li>
 *   <li><b>查不到</b>（{@code Optional.empty}）与<b>配置没装载</b>（抛）是两件事：
 *       前者是正常业务结论，后者是装配错误。</li>
 * </ul>
 */
public class JsonlItemCatalogTest {

    @Before
    public void setUp() {
        clearAll();
    }

    @After
    public void cleanup() {
        clearAll();
    }

    private static void clearAll() {
        CurrencyCatalog.clear();
        StuffCatalog.clear();
    }

    private static LoadedTable<CurrencyConfig> currencies(CurrencyConfig... rows) {
        Map<String, CurrencyConfig> byKey = new LinkedHashMap<>();
        for (CurrencyConfig row : rows) {
            byKey.put(Long.toString(row.id()), row);
        }
        return new LoadedTable<>("currency", List.of(rows), byKey);
    }

    private static LoadedTable<StuffConfig> stuff(StuffConfig... rows) {
        Map<String, StuffConfig> byKey = new LinkedHashMap<>();
        for (StuffConfig row : rows) {
            byKey.put(Long.toString(row.id()), row);
        }
        return new LoadedTable<>("stuff", List.of(rows), byKey);
    }

    private static void installDefaults() {
        CurrencyCatalog.install(currencies(
                new CurrencyConfig(1101001L, "铜钱", 1, true, 0, 0, false, false),
                new CurrencyConfig(1101002L, "元宝", 1, true, 9999, 100, true, false),
                new CurrencyConfig(1101003L, "停用币", 3, false, 0, 0, false, false)));
        StuffCatalog.install(stuff(
                new StuffConfig(2500001L, "牧草", true, 9999),
                new StuffConfig(2500002L, "旧材料", false, 0)));
    }

    @Test
    public void 货币的物品上限映射到maxAmount() {
        installDefaults();

        ItemDefine define = JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 1101002).orElseThrow();

        assertEquals(ItemType.CURRENCY, define.type());
        assertEquals(1101002, define.id());
        assertEquals(100L, define.maxAmount());
        assertTrue(define.limited());
        assertTrue(define.using());
    }

    @Test
    public void 货币上限为0表示不限() {
        installDefaults();

        ItemDefine define = JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 1101001).orElseThrow();

        assertEquals(0L, define.maxAmount());
        assertFalse(define.limited());
    }

    @Test
    public void 材料没有持有上限所以maxAmount为0() {
        installDefaults();

        ItemDefine define = JsonlItemCatalog.INSTANCE.define(ItemType.PROP, 2500001).orElseThrow();

        assertEquals(ItemType.PROP, define.type());
        assertEquals(2500001, define.id());
        assertEquals("材料的 9999 是单格堆叠上限，不是持有上限", 0L, define.maxAmount());
        assertFalse(define.limited());
        assertTrue(define.using());
    }

    @Test
    public void 停用的定义using为false() {
        installDefaults();

        assertFalse(JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 1101003).orElseThrow().using());
        assertFalse(JsonlItemCatalog.INSTANCE.define(ItemType.PROP, 2500002).orElseThrow().using());
    }

    @Test
    public void 查不到的id返回空() {
        installDefaults();

        Optional<ItemDefine> missing = JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 999);
        assertTrue("id 不存在是正常业务结论", missing.isEmpty());
        assertTrue(JsonlItemCatalog.INSTANCE.define(ItemType.PROP, 888).isEmpty());
    }

    @Test
    public void 类型之间不串() {
        installDefaults();

        // 1101001 是货币；按道具查必须查不到。反过来也一样。
        assertTrue(JsonlItemCatalog.INSTANCE.define(ItemType.PROP, 1101001).isEmpty());
        assertTrue(JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 2500001).isEmpty());
    }

    @Test
    public void 非正数id返回空而不是抛() {
        installDefaults();

        assertTrue(JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 0).isEmpty());
        assertTrue(JsonlItemCatalog.INSTANCE.define(ItemType.PROP, -1).isEmpty());
    }

    @Test
    public void 配置没装载时抛而不是返回空() {
        // 不 installDefaults：装配错误必须显式暴露，不能被当成「这个 id 不存在」。
        try {
            JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 1101001);
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("currency"));
            assertTrue(e.getMessage(), e.getMessage().contains("还没有装载"));
        }
    }

    @Test
    public void 类型为空时抛() {
        installDefaults();

        try {
            JsonlItemCatalog.INSTANCE.define(null, 1);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("类型不能为空"));
        }
    }
}
