package com.zyd.game.gameserver.db;

import com.zyd.game.gameserver.db.config.ConnPoolSpec;
import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.DbSpec;
import com.zyd.game.jdbc.pool.DriverPreflight;
import com.zyd.game.jdbc.pool.DriverRef;

import java.util.ArrayList;
import java.util.List;

/**
 * <b>启动期驱动体检（本工程的装配侧）</b>：把自有配置树里的驱动配置翻译成 {@link DriverRef}，
 * 判定与日志全部在公共模块的 {@link DriverPreflight} 里。
 *
 * <h2>为什么只留翻译这一层</h2>
 * 「哪些驱动加载不到、怎么汇总、怎么修」与具体配置来源无关，已在 {@code data-support} 里；
 * 这里只剩「遍历本工程的配置树」这一件与 {@code db.config} 类型绑定的事。
 *
 * <h2>它不改任何东西</h2>
 * 只读检查 + 日志。<b>不会</b>替调用方改驱动、也不会自动 UPDATE 数据库 —— 那是部署方的数据，
 * 自动改写会让「谁动了生产配置」无从追溯。
 *
 * <h2>为什么提示语只有一套（2026-11-19 改）</h2>
 * 原来有两套：一套提示「去把 {@code connPoolClassName} 改成自有连接池」，另一套说明
 * 「已经在用自有连接池」。第二套存在的原因是：那个连接池类同时是「反射创建入口」，
 * 所以「配置指向它 / 不指向它」是两个真实状态。退出 {@code dbconnector} 之后，
 * 建池固定走 {@code DbManager} + {@code data-support}，<b>配置里的 {@code connPoolClassName}
 * 不再参与建池</b>，于是只剩一种状态 —— 两套提示必然有一套是假信息（2026-11-17 实测：
 * 改完配置后日志仍在提示「去改配置」，读起来像改了没生效）。现在只有一套：
 * 说明「驱动列与 classpath 不一致，但连接仍会建立」。
 *
 * <p><b>并发</b>：启动期单线程调用一次。
 */
public final class DbDriverPreflight {

    /**
     * 加载不到驱动时的修法提示。
     *
     * <p>写成常量而不是拼在调用点，是为了让「改措辞时只改一处」——部署文档引用的也是同一段话。
     *
     * <p><b>为什么先说明「连接仍会建立」</b>：建池走 {@code HikariPools}，驱动类名加载不到时
     * 交给 JDBC 4 按 URL 前缀自动发现（实测：配置写 MySQL 驱动、classpath 上只有 MariaDB 驱动时，
     * 进程正常启动并完成登录）。不先说这一句，读者会以为「有 WARN 就一定连不上」，
     * 于是把一条「配置漂移」当成「故障」去查。
     */
    static final String FIX_HINT =
            "② 这些连接仍会建立 —— 驱动类名加载不到时按 JDBC 4 的 URL 前缀自动发现"
                    + "（建池走 HikariPools，不强制指定驱动类名）。这条 WARN 的剩余含义是"
                    + "「资源库里的驱动列与当前 classpath 不一致」（配置漂移）：建议把驱动列改成"
                    + "classpath 上实际存在的驱动名，或留空。\n"
                    + "  详见 docs/reference/user-guide/start.md 的「路径 C 的数据库」JDBC 驱动小节。";

    private DbDriverPreflight() {
    }

    /**
     * 检查一份配置树，把加载不到的驱动汇总成一条 WARN。
     *
     * @param groups 配置树（{@code ResourceDbConfigLoader} 的产物）；为 {@code null} 或空时什么也不做
     */
    public static void report(List<DbGroupSpec> groups) {
        DriverPreflight.report(collect(groups), FIX_HINT);
    }

    /**
     * 把配置树摊平成 {@code 驱动 + URL} 的列表；只收有连接池配置的库。
     *
     * <p>包可见是为了能被用例直接覆盖 —— 真实资源库里的驱动列随部署环境变化，
     * 用真实数据写断言等于「换台机器就红」。
     */
    static List<DriverRef> collect(List<DbGroupSpec> groups) {
        List<DriverRef> refs = new ArrayList<DriverRef>();
        if (groups == null) {
            return refs;
        }
        for (DbGroupSpec group : groups) {
            for (DbSpec db : group.dbs()) {
                for (ConnPoolSpec pool : db.connPools()) {
                    refs.add(new DriverRef(pool.driver(), pool.url()));
                }
            }
        }
        return refs;
    }
}
