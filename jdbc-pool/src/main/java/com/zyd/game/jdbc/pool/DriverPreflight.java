package com.zyd.game.jdbc.pool;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * <b>启动期驱动体检</b>：建连接池之前先看「配置给每个连接配的驱动类，在当前 classpath 上到底能不能加载」，
 * 加载不到就记一条<b>指名修法</b>的 WARN。
 *
 * <h2>为什么需要它</h2>
 * 驱动类名常常存在数据库里，而装配连接池时若<b>无条件</b> {@code setDriverClassName(...)}，
 * 「库里写 MySQL 驱动、包里只有 MariaDB 驱动」的现象是一串看起来像配置/网络问题的错误：
 * <pre>
 * load db(DbInfo[aliasName=gmlog, ...]) error.
 * Failed to load driver class com.mysql.cj.jdbc.Driver from HikariConfig class classloader
 * </pre>
 * 而真相只是「驱动列与实际 classpath 不一致」。这条日志把修法写在现场，省掉一轮排查。
 *
 * <h2>它不改任何东西</h2>
 * 只读检查 + 日志。<b>不会</b>替调用方改驱动、也不会自动 UPDATE 数据库 —— 那是部署方的数据，
 * 自动改写会让「谁动了生产配置」无从追溯。
 *
 * <h2>并发</h2>
 * 纯静态工具，启动期单线程调用一次即可；重复调用只是多打几条日志。
 */
public final class DriverPreflight {

    private static final Logger LOG = LoggerFactory.getLogger(DriverPreflight.class);

    private DriverPreflight() {
    }

    /**
     * 检查一批「驱动 + 连接地址」，把加载不到的驱动汇总成<b>一条</b> WARN。
     *
     * <p>汇总成一条而不是每条一次：一个坏驱动常常影响十几个库，逐条打会把启动日志淹掉，
     * 而运维只会看到「又是一堆错误」。
     *
     * <p><b>后果由调用方说</b>：本方法<b>不判断</b>「这些连接到底建不建得起来」——那取决于
     * 用的是哪个连接池实现（{@link HikariPools} 会退化成按 URL 自动发现，因此照样连得上；
     * 而无条件 {@code setDriverClassName} 的实现会直接失败）。写死成
     * 「这些连接会建不起来」在第一种情况下就是假警报，所以这句话交给
     * {@code extraFixHint} 的作者按实际装配来写。
     *
     * @param refs         待检查的记录，可为 null（什么也不做）
     * @param extraFixHint 额外的修法提示，追加在通用修法之后；可为 null。
     *                     装配层用它给出「本工程特有的第二条路」以及「加载不到的真实后果」
     */
    public static void report(Collection<DriverRef> refs, String extraFixHint) {
        Map<String, List<String>> unloadable = findUnloadable(refs);
        if (unloadable.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder(256);
        sb.append("<DriverPreflight> 有 ").append(unloadable.size())
                .append(" 个驱动类在当前 classpath 上加载不到：");
        for (Map.Entry<String, List<String>> entry : unloadable.entrySet()) {
            sb.append("\n  driver=").append(entry.getKey()).append(" 用于：")
                    .append(String.join(", ", entry.getValue()));
        }
        sb.append("\n修法：")
                .append("\n  ① 让配置里的驱动与包里的驱动一致（改配置的驱动列，或把对应的驱动 jar 放进 lib/）；");
        if (extraFixHint != null && !extraFixHint.isBlank()) {
            sb.append("\n  ").append(extraFixHint);
        }
        LOG.warn(sb.toString());
    }

    /**
     * 找出「非空但加载不到」的驱动类，按驱动类名聚合出受影响的连接地址。
     *
     * <p>空 / null 的驱动<b>不算问题</b>：{@link HikariPools} 会走 JDBC 4 自动发现。
     * 把它报成问题的话，每次启动都有一条假 WARN，运维很快就不看了 —— 体检的价值就没了。
     *
     * @param refs 待检查的记录，可为 null
     * @return 驱动类名 → 受影响的连接地址；没有问题时为空表（不是 null）
     */
    public static Map<String, List<String>> findUnloadable(Collection<DriverRef> refs) {
        Map<String, List<String>> result = new LinkedHashMap<String, List<String>>();
        if (refs == null) {
            return result;
        }
        for (DriverRef ref : refs) {
            String driver = ref.driver();
            if (driver == null || driver.trim().isEmpty()) {
                continue;
            }
            String trimmed = driver.trim();
            if (isLoadable(trimmed)) {
                continue;
            }
            List<String> usedBy = result.get(trimmed);
            if (usedBy == null) {
                usedBy = new ArrayList<String>();
                result.put(trimmed, usedBy);
            }
            usedBy.add(ref.location());
        }
        return result;
    }

    /** 用本模块自己的 classloader 判断，与 {@link HikariPools} 的判定保持一致（同一个类加载器）。 */
    public static boolean isLoadable(String className) {
        if (className == null || className.trim().isEmpty()) {
            return false;
        }
        try {
            Class.forName(className.trim(), false, DriverPreflight.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
