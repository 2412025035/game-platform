package com.zyd.game.gameserver.module.item;

import com.zyd.game.gameserver.module.item.currency.CurrencyCatalog;
import com.zyd.game.gameserver.module.item.currency.CurrencyConfig;
import com.zyd.game.gameserver.module.item.stuff.StuffCatalog;
import com.zyd.game.gameserver.module.item.stuff.StuffConfig;
import com.zyd.game.config.runtime.LoadedTable;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemGrantPlan;
import com.zyd.game.misc.item.ItemGrantPlanner;
import com.zyd.game.misc.item.ItemOverflowPolicy;
import com.zyd.game.misc.item.ItemRef;
import com.zyd.game.misc.item.ItemStorageMode;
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
    public void 货币声明为ledger形态材料仍是row() {
        installDefaults();

        assertEquals("货币要能追扣到负数、能逐条解释，是流水物品",
                ItemStorageMode.LEDGER, JsonlItemCatalog.INSTANCE
                        .define(ItemType.CURRENCY, 1101001).orElseThrow().storage());
        assertEquals("材料没有审计需求：只写余额",
                ItemStorageMode.ROW, JsonlItemCatalog.INSTANCE
                        .define(ItemType.PROP, 2500001).orElseThrow().storage());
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
    public void 勾了超出上限发邮件的货币读出MAIL策略() {
        installDefaults();

        ItemDefine define = JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 1101002).orElseThrow();

        assertEquals("有上限 + 勾了发邮件 = 溢出转邮件",
                ItemOverflowPolicy.MAIL, define.overflow().policy());
        assertTrue("运行期要能按这个策略算出「溢出转邮箱」",
                ItemGrantPlanner.plan(define, 100L, 5L).mailed() == 5L);
    }

    @Test
    public void 没勾发邮件的货币读出CLAMP策略() {
        CurrencyCatalog.install(currencies(
                new CurrencyConfig(1101004L, "有上限但不发邮件", 1, true, 0, 100, false, false)));

        ItemDefine define = JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 1101004).orElseThrow();

        assertEquals(ItemOverflowPolicy.CLAMP, define.overflow().policy());
    }

    @Test
    public void 不限上限却勾了发邮件时按截断处理() {
        // 表里有这种行（limit=0 且 sendMail=1）：不限上限永远不会溢出，勾选不生效。
        // 映射必须退化成 CLAMP —— 否则 ItemDefine 构造期那条「不限就别配策略」会让整份配置起不来。
        CurrencyCatalog.install(currencies(
                new CurrencyConfig(1101005L, "不限上限却勾发邮件", 1, true, 0, 0, true, false)));

        ItemDefine define = JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 1101005).orElseThrow();

        assertFalse(define.limited());
        assertEquals(ItemOverflowPolicy.CLAMP, define.overflow().policy());
    }

    @Test
    public void 溢出策略列可以声明整笔拒收() {
        CurrencyCatalog.install(currencies(
                new CurrencyConfig(1101006L, "溢出拒收", 1, true, 0, 100, false, false,
                        "reject", "", 0L)));

        ItemDefine define = JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 1101006).orElseThrow();

        assertEquals("配置写了 reject 就以新列为准，不再按「没勾发邮件 = 截断」推断",
                ItemOverflowPolicy.REJECT, define.overflow().policy());
        ItemGrantPlan plan = ItemGrantPlanner.plan(define, 100L, 5L);
        assertTrue(plan.rejected());
        assertEquals("拒收是一件都不发", 0L, plan.granted());
        assertEquals(5L, plan.overflow());
    }

    @Test
    public void 溢出策略列可以声明折算目标与比例() {
        CurrencyCatalog.install(currencies(
                new CurrencyConfig(1101007L, "溢出折算", 1, true, 0, 100, false, false,
                        "convert", "currency.1101001", 10L),
                new CurrencyConfig(1101001L, "铜钱", 1, true, 0, 0, false, false)));

        ItemDefine define = JsonlItemCatalog.INSTANCE.define(ItemType.CURRENCY, 1101007).orElseThrow();

        assertEquals(ItemOverflowPolicy.CONVERT, define.overflow().policy());
        assertEquals(new ItemRef(ItemType.CURRENCY, 1101001), define.overflow().target());
        assertEquals(10L, define.overflow().ratio());

        ItemGrantPlan plan = ItemGrantPlanner.plan(define, 100L, 15L);
        assertEquals("上限已满：15 件全部是溢出", 15L, plan.overflow());
        assertEquals(ItemType.CURRENCY, plan.converted().type());
        assertEquals(1101001, plan.converted().defineId());
        assertEquals("10:1 折算：15 件换 1 件，余 5 截断", 1L, plan.converted().amount());
        assertEquals(5L, plan.convertedRemainder());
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
