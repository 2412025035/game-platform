package com.zyd.game.gameserver.user.record;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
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
 * 账号在线记录 DAO 的分片重载（纯逻辑：两个记账执行器冒充两个账号库）。
 *
 * <h2>为什么值得单独测</h2>
 * 账号在线记录与账号主数据必须落同一个库；旧实现直接取 {@code "account"} 库组，
 * 调用方无法注入路由。这里钉住「单账号」与「批量」都按 {@code accountId} 分组。
 */
public class AccountOnlineRecordDAORoutingTest {

    private static final long ACCOUNT_A = 1L;
    private static final long ACCOUNT_B = 2L;
    private static final long USER_A = 1001L;
    private static final long USER_B = 2001L;
    private static final Date DATE = new Date(1_700_000_000_000L);

    private RecordingShardExecutor accountA;
    private RecordingShardExecutor accountB;
    private ShardRouter router;

    @Before
    public void setUp() {
        accountA = new RecordingShardExecutor("account_a");
        accountB = new RecordingShardExecutor("account_b");
        Map<String, SqlExecutor> byTarget = new LinkedHashMap<String, SqlExecutor>();
        byTarget.put("account_a.accountonlinerecord", accountA);
        byTarget.put("account_b.accountonlinerecord", accountB);
        router = new FunctionUserShardRouter(
                accountId -> (accountId == ACCOUNT_A ? "account_a" : "account_b")
                        + ".accountonlinerecord",
                byTarget::get);
    }

    @Test
    public void singleAccountWritesGoToTheOwnersShard() {
        AccountOnlineRecordDAO.increaseLoginCount(router, ACCOUNT_A, USER_A, DATE);
        AccountOnlineRecordDAO.increaseLoginCount(router, ACCOUNT_B, USER_B, DATE);

        assertEquals(1, accountA.updates().size());
        assertEquals(1, accountB.updates().size());
    }

    @Test
    public void onlineSecondsBatchGoesToTheOwnersShard() {
        List<UserOnlineRecordDAO.OnlineRecord> rows =
                Collections.singletonList(new UserOnlineRecordDAO.OnlineRecord(DATE, 10));
        AccountOnlineRecordDAO.insertOrUpdateOnlineSeconds(router, ACCOUNT_A, USER_A, rows);

        assertEquals(1, accountA.updates().size());
        assertEquals(0, accountB.updates().size());
    }

    @Test
    public void batchWritesAreGroupedByAccountShard() {
        AccountOnlineRecordDAO.increaseLoginCount(router,
                Arrays.asList(new Long[] {ACCOUNT_A, USER_A}, new Long[] {ACCOUNT_B, USER_B}), DATE);

        assertEquals(1, accountA.updates().size());
        assertEquals(1, accountB.updates().size());
    }
}
