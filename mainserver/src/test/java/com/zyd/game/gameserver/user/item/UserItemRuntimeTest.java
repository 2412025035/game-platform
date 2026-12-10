package com.zyd.game.gameserver.user.item;

import com.zyd.game.gameserver.config.tables.ConfigTablesInitial;
import com.zyd.game.gameserver.module.item.JsonlItemCatalog;
import com.zyd.game.gameserver.module.item.currency.CurrencyCatalog;
import com.zyd.game.gameserver.module.item.currency.CurrencyConfig;
import com.zyd.game.gameserver.module.item.stuff.StuffCatalog;
import com.zyd.game.gameserver.module.item.stuff.StuffConfig;
import com.zyd.game.config.runtime.LoadedTable;
import com.zyd.game.misc.item.ItemType;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link UserItemRuntime} 的用例：可用性要求「物品库 + 物品定义」同时具备，缺哪个要说清楚。
 *
 * <p>这条规则不是洁癖：{@code UserItemService} 第一次查定义就会抛「还没有装载」，
 * 所以「有库但没配置」的写服务等于一个定时炸弹 —— 它要么在启动期就被判为不可用，
 * 要么在第一次发放时才炸，而那时离部署已经过去很久。
 */
public class UserItemRuntimeTest {

    /** 最小仓储：本用例只关心「有没有库」，不关心怎么存。 */
    private static final class NoopStore implements ItemStore {
        @Override
        public Map<Integer, Long> read(long userId, ItemType type) {
            return Map.of();
        }

        @Override
        public void add(long userId, ItemType type, int defineId, long amount) {
        }

        @Override
        public boolean subtract(long userId, ItemType type, int defineId, long amount) {
            return false;
        }
    }

    @Before
    public void setUp() {
        clearAll();
    }

    @After
    public void cleanup() {
        clearAll();
    }

    private static void clearAll() {
        UserItemRuntime.uninstall();
        CurrencyCatalog.clear();
        StuffCatalog.clear();
    }

    private static UserItemService newService() {
        return new UserItemService(JsonlItemCatalog.INSTANCE, new NoopStore());
    }

    private static void installCurrency() {
        CurrencyConfig row = new CurrencyConfig(1L, "铜钱", 1, true, 0, 0, false, false);
        Map<String, CurrencyConfig> byKey = new LinkedHashMap<>();
        byKey.put("1", row);
        CurrencyCatalog.install(new LoadedTable<>("currency", List.of(row), byKey));
    }

    private static void installStuff() {
        StuffConfig row = new StuffConfig(2L, "牧草", true, 0);
        Map<String, StuffConfig> byKey = new LinkedHashMap<>();
        byKey.put("2", row);
        StuffCatalog.install(new LoadedTable<>("stuff", List.of(row), byKey));
    }

    @Test
    public void 未安装时不可用且原因指向物品库() {
        assertFalse(UserItemRuntime.isAvailable());
        assertTrue(UserItemRuntime.service().isEmpty());
        String reason = UserItemRuntime.unavailableReason().orElseThrow();
        assertTrue(reason, reason.contains(ItemStoreConfig.CONFIG_PATH_PROPERTY));
    }

    @Test
    public void 有库但没有内容表产物时不可用() {
        UserItemRuntime.install(newService());

        assertFalse(UserItemRuntime.isAvailable());
        assertTrue("不可用时不能把服务交出去：它第一次查定义就会抛",
                UserItemRuntime.service().isEmpty());
        String reason = UserItemRuntime.unavailableReason().orElseThrow();
        assertTrue(reason, reason.contains(ConfigTablesInitial.CONFIG_DIR_PROPERTY));
    }

    @Test
    public void 库与两张表都在时才可用() {
        UserItemRuntime.install(newService());
        installCurrency();
        installStuff();

        assertTrue(UserItemRuntime.isAvailable());
        assertTrue(UserItemRuntime.service().isPresent());
        assertTrue(UserItemRuntime.unavailableReason().isEmpty());
    }

    @Test
    public void 只装了其中一张表也不可用() {
        UserItemRuntime.install(newService());
        installCurrency();

        assertFalse("缺 stuff 时同样没有完整定义", UserItemRuntime.isAvailable());
        assertTrue(UserItemRuntime.service().isEmpty());
    }

    @Test
    public void 卸载后回到不可用() {
        UserItemRuntime.install(newService());
        installCurrency();
        installStuff();
        assertTrue(UserItemRuntime.isAvailable());

        UserItemRuntime.uninstall();

        assertFalse(UserItemRuntime.isAvailable());
        assertTrue(UserItemRuntime.service().isEmpty());
    }

    @Test
    public void 没有同步刷库口了() {
        // 2026-11-30 用户定：GM 发放与游戏内写入走同一个节奏，不再有「回 COMMITTED 前先落盘」的旁路。
        // 判据是「这个类型上没有 flushNow 这个方法」—— 用反射钉住，防止有人把它加回来
        // 而没想清楚「什么时候刷、失败怎么算」这两条语义。
        UserItemRuntime.install(newService());
        for (java.lang.reflect.Method method : UserItemRuntime.class.getDeclaredMethods()) {
            if (method.getName().equals("flushNow")) {
                throw new AssertionError("UserItemRuntime 不该再有 flushNow："
                        + "GM 发放走游戏服自己的刷库节奏（见 PeerItemGrantOperation 的类注释）");
            }
        }
    }

    @Test
    public void 重复安装抛() {
        UserItemRuntime.install(newService());

        try {
            UserItemRuntime.install(newService());
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("已经安装过"));
        }
    }

    @Test
    public void 安装null抛() {
        try {
            UserItemRuntime.install(null);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("不能为 null"));
        }
    }

    @Test
    public void 可用时拿到的服务就是装进去的那个() {
        UserItemService service = newService();
        UserItemRuntime.install(service);
        installCurrency();
        installStuff();

        assertEquals(service, UserItemRuntime.service().orElseThrow());
    }
}
