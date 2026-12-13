package com.zyd.game.gameserver.db.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zaxxer.hikari.HikariConfig;
import com.zyd.game.gameserver.db.config.ResourceDbConfigLoader.LogicDb;
import com.zyd.game.gameserver.db.config.ResourceDbConfigLoader.PhysicalDb;
import com.zyd.game.gameserver.db.conf.ScopedConf;
import com.zyd.game.gameserver.db.conf.ScopedConf.ConfRow;
import com.zyd.game.jdbc.pool.HikariPools;

/**
 * 「配置行 → 配置树 → 建池」整条路径的<b>不连库</b>用例：资源库 {@code connPool} 段里的行，
 * 读出来之后必须能原样交给 {@code HikariPools}。
 *
 * <h2>为什么值得测</h2>
 * {@code ResourceDbConfigLoaderTest} 要连真实资源库，没有资源库时整类跳过；而 golden 向量是对照
 * 「读出来什么」，不看「读出来的东西建池层收不收」。2026-12-13 实测的失败就落在这个缝里：
 * 资源库有 {@code connPool/connPoolProperties=connPool} 这一行时，这个键和池参数落在同一段，
 * 一路传到建池层，进程在 {@code ZoneService.init} 处启动失败，而所有用例都是绿的。
 *
 * <h2>为什么用写死的行</h2>
 * 行的形状照 {@code db/schema/92-resource.local-overlay.sql} 的 {@code connPool} 段抄，
 * 不依赖任何数据库，所以它在普通构建里一定跑得到。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code ResourceDbConfigLoader.withoutDirectives} 改成原样返回 →
 * {@link #directiveKeysNeverReachThePoolLayer()} 红（建池层抛「没有对应的 Hikari 配置项」）；
 * 在 {@code HikariPools} 里给这两个键加白名单 →
 * {@code HikariPoolsTest.resourceConfDirectiveKeysAreRejected} 红。
 */
public class ResourceDbConfigLoaderRowsTest {

    private static final String URL = "jdbc:mysql://${IP}:${Port}/?permitMysqlScheme=true";

    @Test
    public void directiveKeysNeverReachThePoolLayer() {
        List<ConfRow> rows = localOverlayRows();
        rows.add(row("connPool", "%/%/%", "connPoolProperties", "connPool"));

        ConnPoolSpec pool = singlePool(rows);

        Map<String, String> properties = pool.properties();
        assertFalse("connPoolProperties 是「去哪一段取属性」的指示，不是池参数：" + properties,
                properties.containsKey("connPoolProperties"));
        assertFalse("connPoolClassName 是连接池实现的记录，不是池参数：" + properties,
                properties.containsKey("connPoolClassName"));
        assertEquals("连接池实现的记录仍然要读进配置树", "own", pool.className());

        // 不抛就是通过：建池层只认 Hikari 的属性名，没有白名单
        HikariConfig config = new HikariConfig();
        HikariPools.populateExtraProperties(config, properties);
        assertEquals("maximumPoolSize 必须真的生效", 10, config.getMaximumPoolSize());
        assertEquals("minimumIdle 必须真的生效", 2, config.getMinimumIdle());
    }

    /**
     * 没写 {@code connPoolProperties} 这一行时取缺省（{@code connPool} 自身），结果必须一样。
     * 否则「写了这一行」和「没写」会读出两棵不同的树。
     */
    @Test
    public void omittedDirectiveRowReadsTheSameProperties() {
        assertEquals(singlePool(localOverlayRows()).properties(),
                singlePool(plus(localOverlayRows(), row("connPool", "%/%/%", "connPoolProperties", "connPool")))
                        .properties());
    }

    /**
     * {@code connPoolProperties} 指向别的配置类型时，从那一段取池参数。
     */
    @Test
    public void directivePointsAtAnotherSection() {
        List<ConfRow> rows = localOverlayRows();
        rows.add(row("connPool", "%/%/%", "connPoolProperties", "hikariPool"));
        rows.add(row("hikariPool", "%/%/%", "maximumPoolSize", "30"));
        rows.add(row("hikariPool", "%/%/%", "maxLifetime", "1800000"));

        ConnPoolSpec pool = singlePool(rows);

        HikariConfig config = new HikariConfig();
        HikariPools.populateExtraProperties(config, pool.properties());
        assertEquals("池参数来自 connPoolProperties 指向的那一段", 30, config.getMaximumPoolSize());
        assertEquals(1800000L, config.getMaxLifetime());
    }

    /** 与 {@code 92-resource.local-overlay.sql} 的 {@code resourceconf} 取值逐行对应。 */
    private static List<ConfRow> localOverlayRows() {
        List<ConfRow> rows = new ArrayList<ConfRow>();
        rows.add(row("dbGroup", "%", "availableDbGroups", "resource"));
        rows.add(row("db", "%", "driver", ""));
        rows.add(row("db", "%", "url", URL));
        rows.add(row("db", "%", "accountLevel", "2"));
        rows.add(row("db", "%", "cipherPwd", "false"));
        rows.add(row("db", "%", "enableMasterSlave", "false"));
        rows.add(row("db", "%", "enableJdbcMonitor", "false"));
        rows.add(row("connPool", "%/%/%", "connPoolClassName", "own"));
        rows.add(row("connPool", "%/%/%", "maximumPoolSize", "10"));
        rows.add(row("connPool", "%/%/%", "minimumIdle", "2"));
        rows.add(row("connPool", "%/%/%", "connectionTimeout", "10000"));
        rows.add(row("connPool", "%/%/%", "idleTimeout", "600000"));
        return rows;
    }

    private static List<ConfRow> plus(List<ConfRow> rows, ConfRow extra) {
        List<ConfRow> copy = new ArrayList<ConfRow>(rows);
        copy.add(extra);
        return copy;
    }

    private static ConfRow row(String confType, String confScopes, String confKey, String confValue) {
        return new ConfRow("%", confType, confScopes, confKey, confValue);
    }

    private static ConnPoolSpec singlePool(List<ConfRow> rows) {
        List<DbGroupSpec> groups = ResourceDbConfigLoader.build(new String[]{"mainserver"},
                ScopedConf.fromRows(new String[]{"mainserver"}, rows),
                Collections.singletonList(new LogicDb("resource", "resource", "resource", new String[]{"rds001"})),
                Collections.singletonList(new PhysicalDb("rds001", "127.0.0.1", 3306,
                        "a/p", "root/pwd", "b/p")));
        assertEquals(1, groups.size());
        List<DbSpec> dbs = groups.get(0).dbs();
        assertEquals(1, dbs.size());
        assertTrue("URL 里的 ${IP} / ${Port} 必须已替换：" + dbs.get(0).connPools().get(0).url(),
                dbs.get(0).connPools().get(0).url().startsWith("jdbc:mysql://127.0.0.1:3306/"));
        return dbs.get(0).connPools().get(0);
    }
}
