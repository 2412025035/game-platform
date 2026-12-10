package com.zyd.game.gameserver.db;

import com.zyd.game.gameserver.db.config.ConnPoolSpec;
import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.DbSpec;
import com.zyd.game.jdbc.pool.DriverRef;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * {@link DbDriverPreflight} 的两条守卫：<b>摊平结果对得上</b>、<b>提示语不说假话</b>。
 *
 * <h2>为什么值得测（这是实测踩到的）</h2>
 * 2026-11-17 把资源库 {@code ResourceConf} 的 {@code connPoolClassName} 指向自有连接池之后跑真实进程，
 * 启动日志里仍然出现：
 * <pre>
 * &lt;DriverPreflight&gt; 有 1 个驱动类在当前 classpath 上加载不到，这些连接会建不起来
 * 修法：② 换成不依赖驱动列的自有连接池：把 ... connPoolClassName 改成 ...OwnConnPool
 * </pre>
 * 两处都是假信息：连接<b>建得起来</b>（按 URL 自动发现，进程正常登录并关服），
 * 而「改成 OwnConnPool」是<b>已经做过的事</b>。这种提示会把人引向「改了没生效」的错误方向，
 * 比没有提示更糟。
 *
 * <h2>退出 {@code dbconnector} 之后（2026-11-19）</h2>
 * 建池固定走 {@code DbManager} + {@code data-support}，配置里的 {@code connPoolClassName}
 * <b>不再参与建池</b> —— 所以「去改 connPoolClassName」这句提示本身已经没有可执行的动作，
 * 守卫改成断言它<b>不再出现</b>。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link DbDriverPreflight#FIX_HINT} 里的「仍会建立」删掉 → {@link #hintSaysConnectionsStillWork()} 红；
 * 把「改成 connPoolClassName」加回去 → {@link #hintDoesNotAskToChangeAnIrrelevantKey()} 红；
 * 把 {@link DbDriverPreflight#collect} 的内层循环删掉 → {@link #collectFlattensEveryPool()} 红。
 */
public class DbDriverPreflightHintTest {

    @Test
    public void hintSaysConnectionsStillWork() {
        String hint = DbDriverPreflight.FIX_HINT;

        assertTrue("必须先说「连接仍会建立」——否则读者会把配置漂移当成故障：" + hint,
                hint.contains("仍会建立"));
        assertTrue("要指名真实原因（驱动列与 classpath 不一致）", hint.contains("classpath 不一致"));
    }

    @Test
    public void hintDoesNotAskToChangeAnIrrelevantKey() {
        String hint = DbDriverPreflight.FIX_HINT;

        assertFalse("建池已不走配置里的连接池类名，再提示改它等于让人做无用功：" + hint,
                hint.contains("connPoolClassName"));
        assertFalse("不得再说「连接会建不起来」—— 与事实相反：" + hint, hint.contains("建不起来"));
    }

    @Test
    public void collectFlattensEveryPool() {
        List<DbGroupSpec> groups = new ArrayList<DbGroupSpec>();
        groups.add(group("user", db("user_0", pool("com.mysql.jdbc.Driver", "jdbc:mysql://h1:3306/")),
                db("user_1", pool("org.mariadb.jdbc.Driver", "jdbc:mysql://h2:3306/"))));
        groups.add(group("resource", db("resource", pool("", "jdbc:mysql://h3:3306/"))));

        List<DriverRef> refs = DbDriverPreflight.collect(groups);

        assertEquals("每个连接池都要摊平一条（漏掉就是「某个库的驱动没体检」）", 3, refs.size());
        assertEquals("jdbc:mysql://h1:3306/", refs.get(0).location());
        assertEquals("驱动名要原样带出（空字符串也算配置值）", "", refs.get(2).driver());
    }

    @Test
    public void collectToleratesNullOrEmpty() {
        assertTrue(DbDriverPreflight.collect(null).isEmpty());
        assertTrue(DbDriverPreflight.collect(Collections.<DbGroupSpec>emptyList()).isEmpty());
    }

    private static DbGroupSpec group(String name, DbSpec... dbs) {
        List<DbSpec> list = new ArrayList<DbSpec>();
        Collections.addAll(list, dbs);
        return new DbGroupSpec("com.zyd.game.gameserver.db.runtime.SingleDbGroup", name,
                Collections.<String, String>emptyMap(), list);
    }

    private static DbSpec db(String alias, ConnPoolSpec... pools) {
        List<ConnPoolSpec> list = new ArrayList<ConnPoolSpec>();
        Collections.addAll(list, pools);
        return new DbSpec(alias, alias, "g", false, true, false, list);
    }

    private static ConnPoolSpec pool(String driver, String url) {
        return new ConnPoolSpec("pool-class", driver, url, "u", "p",
                Collections.<String, String>emptyMap());
    }
}
