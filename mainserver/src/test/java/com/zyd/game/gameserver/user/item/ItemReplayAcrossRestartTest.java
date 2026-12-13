package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;

/**
 * <b>「进程重启后按原 commandId 重试」的验收</b>（对应
 * {@code reliable-delivery-design-2026-11-24.md} §4 的验收表）。
 *
 * <h2>它钉的是哪几行</h2>
 * <ul>
 *   <li><b>业务提交前后分别终止</b>：重启后的重放必须查到<b>原提交结果</b>，不再增加数量；</li>
 *   <li><b>两次同命令、同键不同数量</b>：前者只产生一次库存变化；后者拒绝，且不复用不相符的结果；</li>
 *   <li><b>去重容量满 / 结果保留期外重放</b>：本用例不覆盖保留期（那是运维窗口），
 *       只覆盖「内存已清空、判重必须回落数据库」这一条 —— 它正是重启后的处境。</li>
 * </ul>
 *
 * <h2>「重启」是怎么模拟的</h2>
 * 丢弃整套内存态（快照缓存、命令记录内存层、两个日志队列），在<b>同一个库</b>上重新装一套
 * {@link ItemWriteTestFixture}。这正是生产的重启形态：内存全没了，库还在
 * （{@link ItemWriteTestFixture#create} 的注释也把这个用法写成了契约）。
 *
 * <p><b>它不测什么</b>：跨进程同时写同一用户（切服/移交）—— 那要先夺权，见 §3.2.4 ④；
 * 本条只证明「单进程重启后重放不会多发」。
 *
 * <p><b>缺省跳过</b>：本模块不声明 JDBC 驱动，用 {@code -Dplatform.db.properties=<仓库外文件>} 开启。
 */
public class ItemReplayAcrossRestartTest {

    private static final String FIXTURE_DATABASE = "platform_test_item_restart";

    private static final long USER_ID = 6101L;

    private static final int DEFINE_ID = 1;

    private static final long CAP = 100L;

    private static final SimpleItemCatalog CATALOG = SimpleItemCatalog.of(
            new ItemDefine(ItemType.CURRENCY, DEFINE_ID, CAP, true));

    private static Jdbc jdbc;

    @BeforeClass
    public static void openDatabase() {
        jdbc = ItemStoreTestDatabase.open(FIXTURE_DATABASE);
    }

    @AfterClass
    public static void closeDatabase() {
        jdbc = null;
    }

    @After
    public void cleanTables() {
        jdbc.update("DELETE FROM user_item WHERE UserId = ?", USER_ID);
        jdbc.update("DELETE FROM user_item_command WHERE UserId = ?", USER_ID);
        jdbc.update("DELETE FROM user_item_ledger WHERE UserId = ?", USER_ID);
    }

    private static ItemChangeContext grant(String commandId, long amount) {
        return ItemChangeContext.of(USER_ID, ItemChangeReason.GM_GRANT, commandId,
                List.of(Item.of(ItemType.CURRENCY, DEFINE_ID, amount)));
    }

    /**
     * 重启后重放同一条命令：应答仍是成功（对调用方结论不变），但库存只加一次。
     *
     * <p>判据看<b>落库后的余额与命令记录条数</b>，不看接口返回码 —— 返回码在「重放」和
     * 「真的又发了一次」两种情况下都是 {@code SUCCESS}，只有库能区分。
     */
    @Test
    public void replayAfterRestartDoesNotApplyTwice() {
        ItemWriteTestFixture first = ItemWriteTestFixture.create(jdbc, CATALOG);
        assertEquals(ItemResult.SUCCESS, first.service.grant(grant("restart-1", 5L)));
        first.flushAll();

        // 重启：内存全丢，库还在。
        ItemWriteTestFixture restarted = ItemWriteTestFixture.create(jdbc, CATALOG);
        assertEquals("重启后重放必须回原结果，而不是再发一次",
                ItemResult.SUCCESS, restarted.service.grant(grant("restart-1", 5L)));
        restarted.flushAll();

        assertEquals("重放不能重复加", 5L, amountOf());
        assertEquals("重放不该多出命令记录", 1, commandCount());
    }

    /**
     * 重启后同一个 commandId 换了数量：必须报冲突，余额不动。
     *
     * <p><b>为什么这是硬要求</b>：若把「有记录」当成「做过，直接返回成功」，
     * 调用方会以为 6 个也发了；若把记录当新命令覆盖，同一身份就有了两个结果，事后对账无法收敛。
     */
    @Test
    public void conflictingPayloadAfterRestartIsRejected() {
        ItemWriteTestFixture first = ItemWriteTestFixture.create(jdbc, CATALOG);
        assertEquals(ItemResult.SUCCESS, first.service.grant(grant("restart-2", 5L)));
        first.flushAll();

        ItemWriteTestFixture restarted = ItemWriteTestFixture.create(jdbc, CATALOG);
        try {
            restarted.service.grant(grant("restart-2", 6L));
            fail("同一个 commandId 换了载荷应当报冲突");
        } catch (ItemCommandConflictException e) {
            assertEquals("restart-2", e.commandId());
        }
        restarted.flushAll();

        assertEquals("冲突时不能再加一次", 5L, amountOf());
        assertEquals(1, commandCount());
    }

    /**
     * 重启后上限仍然守得住：余额从库加载，写前算的上限判定用的是持久余额，不是空缓存。
     *
     * <p>若快照加载漏了这一步，重启后的第一次发放会从 0 开始算上限，
     * 症状是「每次重启都能再多发一整个上限」。
     */
    @Test
    public void capStillHoldsAfterRestart() {
        ItemWriteTestFixture first = ItemWriteTestFixture.create(jdbc, CATALOG);
        assertEquals(ItemResult.SUCCESS, first.service.grant(grant("fill-1", CAP)));
        first.flushAll();

        ItemWriteTestFixture restarted = ItemWriteTestFixture.create(jdbc, CATALOG);
        assertEquals("重启后必须认出已经满了", ItemResult.EXCEED_LIMIT,
                restarted.service.grant(grant("after-restart", 1L)));
        restarted.flushAll();

        assertEquals(CAP, amountOf());
        assertEquals("被拒绝的命令不写命令记录", 1, commandCount());
    }

    private static long amountOf() {
        List<Long> amounts = jdbc.query(
                "SELECT Amount FROM user_item WHERE UserId = ? AND ItemType = ? AND DefineId = ?",
                rs -> rs.getLong("Amount"), USER_ID, ItemType.CURRENCY.storageName(), DEFINE_ID);
        return amounts.isEmpty() ? 0L : amounts.get(0);
    }

    private static int commandCount() {
        return jdbc.query("SELECT COUNT(*) AS C FROM user_item_command WHERE UserId = ?",
                rs -> rs.getInt("C"), USER_ID).get(0);
    }
}
