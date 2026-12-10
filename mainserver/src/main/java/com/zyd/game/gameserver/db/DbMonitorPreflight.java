package com.zyd.game.gameserver.db;

/**
 * 建池前置校验：<b>配置要求开启 JdbcMonitor 时，classpath 上必须真的有 p6spy</b>。
 *
 * <p><b>p6spy 是什么</b>：<b>开发期</b>的 SQL 排查工具 —— 打印真正执行的 SQL 与耗时。
 * 它不是运行期能力，也不该随发行包分发（{@code jdbcmonitor} / {@code p6spy} 都没有
 * {@code <licenses>} 声明，已于 2026-11-18 退出依赖）。所以共享 / 生产配置里
 * {@code enableJdbcMonitor} 必须保持 {@code false}；只有本机要排查时才临时把 jar 加进 classpath。
 *
 * <p><b>为什么需要这个校验</b>：外部实现看到 {@code enableJdbcMonitor=true} 会把驱动换成
 * {@code com.p6spy.engine.spy.P6SpyDriver}、URL 换成 {@code jdbc:p6spy:...}。jar 不在 classpath 上时，
 * 建池期会抛「没有任何驱动能处理这个 URL」—— 那条报错里<b>既没有库组名、也没有
 * {@code enableJdbcMonitor} 这个词</b>，排查会被引到「驱动配错了」上。
 *
 * <p><b>为什么是启动期失败而不是忽略</b>：仓库约定「一旦配了就必须生效，绝不允许静默退回」。
 * 忽略这条配置的结果是「以为在打 SQL、其实没打」—— 两件事同时成立，而且没有任何信号。
 *
 * <p><b>谁会踩到</b>：资源库 {@code resourceconf} 里 {@code ConfType='db'}、
 * {@code ConfKey='enableJdbcMonitor'} 值为 {@code true} 的行。基线里有一行是
 * {@code AppScopes=mainserver}，而本项目的 {@code Resource_AppScopes} 就是 {@code mainserver}
 * —— 这行在 2026-11-19 之前因为「应用范围那一列失效」一直是死的，修好之后会真的生效。
 *
 * <p><b>并发</b>：无状态；只在启动期单线程调用一次。
 */
public final class DbMonitorPreflight {

    /** 外部实现开启 JdbcMonitor 时会把驱动换成这个类；它由 {@code jdbcmonitor} 构件带进来。 */
    private static final String MONITOR_DRIVER = "com.p6spy.engine.spy.P6SpyDriver";

    private DbMonitorPreflight() {
    }

    /**
     * 检查一个库：要求开启 JdbcMonitor 但驱动不在 classpath 上就抛。
     *
     * @param dbGroupName       库组名（例如 {@code user}）—— 出错时要能直接定位到配置行
     * @param dbName            库别名（例如 {@code userdb1}）
     * @param enableJdbcMonitor 配置里的值
     * @throws IllegalStateException 要求开启但 {@code p6spy} 不在 classpath
     */
    public static void require(String dbGroupName, String dbName, boolean enableJdbcMonitor) {
        require(dbGroupName, dbName, enableJdbcMonitor, isMonitorDriverPresent());
    }

    /** 可注入「驱动是否可用」，供用例覆盖两条分支（本工程 classpath 上没有 p6spy）。 */
    static void require(String dbGroupName, String dbName, boolean enableJdbcMonitor, boolean monitorDriverPresent) {
        if (!enableJdbcMonitor || monitorDriverPresent) {
            return;
        }
        throw new IllegalStateException("<DbMonitorPreflight> 库组「" + dbGroupName + "」的库「" + dbName
                + "」要求开启 JdbcMonitor（enableJdbcMonitor=true），但 classpath 上没有 " + MONITOR_DRIVER
                + " —— jdbcmonitor / p6spy 已于 2026-11-18 随无许可证构件退出。"
                + "p6spy 是开发期的 SQL 排查工具（打印真正执行的 SQL 与耗时），不是运行期能力，所以二选一："
                + "① 共享 / 生产配置里把 ConfType='db'、ConfKey='enableJdbcMonitor' 改成 false（推荐）；"
                + "② 只有本机要排查时才把 jdbcmonitor + p6spy 的 jar 临时加进 classpath"
                + "（不要进发行包 —— 两者都没有 licenses 声明，会重新变成发行阻断）。"
                + "不要让它「配了但不生效」—— 那会让「以为在打 SQL」与「其实没打」同时成立");
    }

    /** {@code p6spy} 是否在 classpath 上；{@code false} 表示本工程退出了 SQL 监控能力。 */
    static boolean isMonitorDriverPresent() {
        try {
            // initialize=false：只探测存在性，不触发对方的静态初始化（那会拉起 p6spy 的全局状态）
            Class.forName(MONITOR_DRIVER, false, DbMonitorPreflight.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}
