package com.zyd.game.gameserver.user;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.db.shard.FunctionUserShardRouter;
import com.zyd.game.gameserver.db.shard.RecordingShardExecutor;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link AccountDAO} 的分片重载（纯逻辑：两个记账执行器冒充两个账号库）。
 *
 * <h2>为什么值得单独测</h2>
 * 账号数据按 {@code accountId} 选库。旧方法在方法体里直接取库，调用方无法注入路由；
 * 新增重载后，路由错误会表现为「读到别人的账号」，而不会抛异常。
 */
public class AccountDAORoutingTest {

    private static final long ACCOUNT_A = 1L;
    private static final long ACCOUNT_B = 2L;

    private RecordingShardExecutor accountA;
    private RecordingShardExecutor accountB;
    private ShardRouter router;

    @Before
    public void setUp() {
        accountA = new RecordingShardExecutor("account_a");
        accountB = new RecordingShardExecutor("account_b");
        Map<String, SqlExecutor> byAlias = new LinkedHashMap<String, SqlExecutor>();
        // FunctionUserShardRouter 的 databaseLookup 收的是完整 targetId，不是库别名
        byAlias.put("account_a.account", accountA);
        byAlias.put("account_b.account", accountB);
        router = new FunctionUserShardRouter(
                accountId -> (accountId == ACCOUNT_A ? "account_a" : "account_b") + ".account",
                byAlias::get);
    }

    @Test
    public void selectAccountGoesToTheOwnersShard() {
        AccountDAO.selectAccount(router, ACCOUNT_A);
        AccountDAO.selectAccount(router, ACCOUNT_B);

        assertEquals(1, accountA.queries().size());
        assertEquals(1, accountB.queries().size());
        assertTrue("查询要带 AccountId：" + accountA.queries().get(0).sql(),
                accountA.queries().get(0).sql().contains("AccountId"));
    }

    @Test
    public void writesGoToTheOwnersShard() {
        AccountDAO.insertAccountData(router, ACCOUNT_A);
        AccountDAO.updateAccountData(router, ACCOUNT_B, null, null);

        assertEquals(1, accountA.updates().size());
        assertEquals(1, accountB.updates().size());
    }

    @Test
    public void accountZoneAndIdCardUseTheSameRouting() {
        AccountDAO.selectZoneIdUserIdByAccountZone(router, ACCOUNT_A, Arrays.asList(7));
        AccountDAO.selectIdCard(router, ACCOUNT_B);

        assertEquals(1, accountA.queries().size());
        assertEquals(1, accountB.queries().size());
        assertTrue(accountA.queries().get(0).sql().contains("account2zone"));
        assertTrue(accountB.queries().get(0).sql().contains("accountidcard"));
    }

    @Test
    public void facilityIdUsesTheSameRouting() {
        AccountDAO.selectFacilityId(router, ACCOUNT_A);

        assertEquals(1, accountA.queries().size());
        assertEquals(0, accountB.queries().size());
    }
}
