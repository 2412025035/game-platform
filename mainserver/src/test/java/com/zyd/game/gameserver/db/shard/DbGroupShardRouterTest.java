package com.zyd.game.gameserver.db.shard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbGroup;
import com.zyd.game.gameserver.db.runtime.DbSqlExecutor;
import com.zyd.game.gameserver.db.runtime.JdbcDb;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link DbGroupShardRouter} 的口径（纯逻辑：两个 {@link JdbcDb} 冒充两个库，不连库）。
 *
 * <h2>为什么值得单独测</h2>
 * 这是老库组（account / config / warzone / 单库用例）接到 {@code ShardedStore} 的桥。
 * 桥接错了的表现是「目标拼对了、但执行器指向另一个库」—— 不会抛异常，只会写错库。
 */
public class DbGroupShardRouterTest {

    private static final long KEY_ZONE7 = 7L;
    private static final long KEY_ZONE8 = 8L;

    private JdbcDb db7;
    private JdbcDb db8;
    private DbGroup group;
    private DbGroupShardRouter router;

    @Before
    public void setUp() {
        db7 = new JdbcDb("user_z7", dataSource());
        db8 = new JdbcDb("user_z8", dataSource());
        group = new DbGroup() {
            @Override
            public String getName() {
                return "user";
            }

            @Override
            public Db getDb(long shardingId) {
                if (shardingId == KEY_ZONE7) {
                    return db7;
                }
                if (shardingId == KEY_ZONE8) {
                    return db8;
                }
                return null;
            }

            @Override
            public Db getDb(Object shardingObject) {
                return getDb(((Number) shardingObject).longValue());
            }

            @Override
            public Db getDefaultDb() {
                return db7;
            }

            @Override
            public Collection<Db> getDbs() {
                return List.of(db7, db8);
            }

            @Override
            public Collection<Db> getDbs(String regexName) {
                return List.of(db7, db8);
            }
        };
        Map<String, Db> byAlias = new LinkedHashMap<String, Db>();
        byAlias.put("user_z7", db7);
        byAlias.put("user_z8", db8);
        router = new DbGroupShardRouter(group, byAlias::get, "c_usercounter");
    }

    @Test
    public void targetOfUsesTheDbChosenByTheGroup() {
        assertEquals("user_z7.c_usercounter", router.targetOf(KEY_ZONE7));
        assertEquals("user_z8.c_usercounter", router.targetOf(KEY_ZONE8));
    }

    @Test
    public void databaseForPointsAtTheSameDbAsTargetOf() {
        SqlExecutor executor7 = router.databaseFor(router.targetOf(KEY_ZONE7));
        SqlExecutor executor8 = router.databaseFor(router.targetOf(KEY_ZONE8));

        assertTrue(executor7 instanceof DbSqlExecutor);
        assertSame("目标 user_z7 必须指向 db7", db7, ((DbSqlExecutor) executor7).db());
        assertSame("目标 user_z8 必须指向 db8", db8, ((DbSqlExecutor) executor8).db());
        assertSame("同一目标每次返回同一个执行器", executor7, router.databaseFor(router.targetOf(KEY_ZONE7)));
    }

    @Test
    public void defaultTargetIsTheGroupsDefaultDb() {
        assertEquals("user_z7.c_usercounter", router.defaultTargetId());
        assertSame(db7, ((DbSqlExecutor) router.databaseFor(router.defaultTargetId())).db());
    }

    @Test
    public void allTargetIdsCoversEveryDbOfTheGroup() {
        assertEquals("建表要覆盖库组里的每个库",
                List.of("user_z7.c_usercounter", "user_z8.c_usercounter"), router.allTargetIds());
    }

    @Test
    public void camelCaseTableNameIsRejectedAtConstruction() {
        try {
            new DbGroupShardRouter(group, alias -> null, "C_UserCounter");
            fail("驼峰表名必须构造期就拒绝：Windows 上它被折叠成小写，Linux 上会找不到表");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要原样报出传进来的名字：" + expected.getMessage(),
                    expected.getMessage().contains("C_UserCounter"));
        }
    }

    @Test
    public void unknownShardKeyIsRejectedInsteadOfFallingBack() {
        try {
            router.targetOf(999L);
            fail("库组选不出库时必须抛，不能回落到默认库");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("999"));
            assertTrue(expected.getMessage().contains("user"));
        }
    }

    @Test
    public void unknownAliasIsRejected() {
        try {
            router.databaseFor("no_such_db.c_usercounter");
            fail("没登记的库别名必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("no_such_db"));
        }
    }

    private static DriverManagerDataSource dataSource() {
        // 只构造、不取连接：本用例只验证目标与执行器的指向，不发 SQL。
        return new DriverManagerDataSource("jdbc:mysql://127.0.0.1:3306/test", "u", "p");
    }
}
