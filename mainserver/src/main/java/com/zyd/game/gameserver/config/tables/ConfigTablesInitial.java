package com.zyd.game.gameserver.config.tables;

import com.zyd.game.config.runtime.ConfigTableException;
import com.zyd.game.config.runtime.ConfigTablesLoader;
import com.zyd.game.config.problem.ConfigProblem;
import com.zyd.game.gameserver.config.ConfigInitial;
import com.zyd.game.gameserver.log.MainLogger;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * <b>启动链的一步</b>：装载内容表产物（目录来自系统属性 {@link #CONFIG_DIR_PROPERTY}）。
 *
 * <h2>通用装载器，不认识具体业务</h2>
 * 本类只做四件事：定位目录、按 provider 声明的表清单校验产物、跑业务校验、逐个安装。
 * 物品、活动、邮件各自的表由各自的 provider 声明 —— 加一个领域只加一个 provider，不改本类。
 * 行数统计这类「某张表叫什么」的知识留在 provider 里，所以这里只记快照标识与表名清单。
 *
 * <h2>默认关闭，配了就必须成功</h2>
 * 不设属性 = 本进程不用文件型配置（已有部署件里没有这些产物，强制要求会让升级即启动失败）。
 * 设了之后，目录不存在 / 清单缺失 / 哈希不符 / 缺表 / 业务规则不过，一律<b>启动失败</b>：
 * 这几种情况的共同点是「这份配置不是我以为的那一份」，继续跑只会让错误出现在更晚的地方。
 *
 * <h2>为什么在连库之前跑</h2>
 * 文件型配置不依赖数据库、Redis 与调度器。放在链的前面可以让「配置本身有问题」尽早失败，
 * 不必先等一次可能超时的连库。
 *
 * <h2>热更怎么接</h2>
 * 热更时重复调用 {@code reload(Path)}：它同样走「校验 → 业务规则 → 安装」，
 * 并先把同一份强类型表整体换进 catalog。失败时抛 {@link ConfigTableException}，
 * 调用方保留旧快照（本类不改动已安装的表，直到校验全部通过）。
 *
 * <p><b>并发</b>：{@code initial()} 与 {@code reload(Path)} 由调用方串行化（启动链 / 热更入口单线程）。
 */
public final class ConfigTablesInitial implements ConfigInitial {

    /**
     * 产物目录的系统属性名。
     *
     * <p>旧名 {@code com.zyd.game.jsonlConfigDir} 仍然被接受（迁移期兼容），新名优先。
     * 写成公开常量是因为部署方按它设 {@code -D}、使用手册按它写，
     * 写成包内可见会逼出第二份字符串字面量，而漂移的表现是「设了没生效」。
     */
    public static final String CONFIG_DIR_PROPERTY = "com.zyd.game.configDir";

    /** 旧属性名（迁移期兼容），新属性为空时回落到它。 */
    public static final String LEGACY_CONFIG_DIR_PROPERTY = "com.zyd.game.jsonlConfigDir";

    /**
     * 配置来源：{@code db}（默认）或 {@code file}。
     *
     * <p>优先级见 {@link ConfigSnapshotSources}：显式 source 优先；没写 source 但写了
     * {@code configDir} 视为 {@code file}；两者都没写才是 {@code db}。
     */
    public static final String CONFIG_SOURCE_PROPERTY = "com.zyd.game.configSource";

    /** 从库读时按哪个环境取生效快照（dev / test / prod）。 */
    public static final String CONFIG_ENV_PROPERTY = "com.zyd.game.configEnv";

    private final List<ConfigTableProvider> providers;

    /** 库来源；{@code null} = 文件模式（用 {@code configDir}）。 */
    private final ConfigSnapshotSource dbSource;

    /** 最近一次成功装载的快照标识（日志对账与「同快照不重复刷」判定用）。 */
    private volatile String lastSnapshotId = "";

    /**
     * 文件模式（{@code -Dcom.zyd.game.configDir=<目录>}）。
     *
     * @param providers 各领域的表声明；顺序即安装顺序
     */
    public ConfigTablesInitial(List<ConfigTableProvider> providers) {
        this(providers, null);
    }

    /**
     * @param providers 各领域的表声明；顺序即安装顺序
     * @param dbSource  库来源；{@code null} = 文件模式
     */
    public ConfigTablesInitial(List<ConfigTableProvider> providers, ConfigSnapshotSource dbSource) {
        this.providers = List.copyOf(providers);
        this.dbSource = dbSource;
    }

    @Override
    public void initial() {
        if (dbSource != null) {
            // 默认路径（2026-12-08）：从库取生效快照 → 落到本地缓存 → 走与文件模式相同的校验/装载。
            Path dir = dbSource.materialize();
            String summary = loadAndInstall(dir);
            MainLogger.defaultLog.info("<ConfigTablesInitial> 已从库装载内容表（{}，快照 {}，缓存 {}）",
                    summary, dbSource.snapshotId(), dir);
            return;
        }
        String dir = System.getProperty(CONFIG_DIR_PROPERTY);
        if (dir == null || dir.isBlank()) {
            dir = System.getProperty(LEGACY_CONFIG_DIR_PROPERTY);
        }
        if (dir == null || dir.isBlank()) {
            MainLogger.defaultLog.info("<ConfigTablesInitial> {} 未配置（文件模式），本进程不加载内容表配置",
                    CONFIG_DIR_PROPERTY);
            return;
        }
        Path root;
        try {
            root = Path.of(dir.trim()).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw new IllegalStateException("配置产物目录不是合法路径：-D" + CONFIG_DIR_PROPERTY
                    + "=" + dir, e);
        }
        if (!Files.isDirectory(root)) {
            throw new IllegalStateException("配置产物目录不存在：" + root
                    + "（来自 -D" + CONFIG_DIR_PROPERTY + "=" + dir + "）。"
                    + "要么改对路径，要么去掉这个 -D（那样本进程不加载内容表配置）");
        }
        String summary = loadAndInstall(root);
        MainLogger.defaultLog.info("<ConfigTablesInitial> 已装载内容表（{}，目录 {}）", summary, root);
    }

    /**
     * 只校验、不安装（{@code reload_tables check <目录>}）。
     *
     * <p>给运维一个「先看看这份能不能装」的动作：校验失败时返回的异常与真正装载时完全一致，
     * 所以「check 过了、reload 失败」不会发生 —— 两者走同一条校验代码。
     *
     * @param root 产物目录
     * @return 人读摘要（快照标识 + 各表行数）
     */
    public String check(Path root) {
        return summaryOf(validate(root.toAbsolutePath().normalize()));
    }

    /**
     * 重新装载（热更入口）。
     *
     * <p>热更的语义是「换一份快照」而不是「改某一行」：调用方把导出好的产物目录传进来，
     * 本方法校验全部通过后才安装；任何一步失败都抛异常，已安装的表保持不变。
     * 安装用 {@code replace}（一次 volatile 写），读方不会看到「未装载」的中间态。
     *
     * @param root 新的产物目录
     * @return 人读摘要（快照标识 + 各表行数）
     */
    public String reload(Path root) {
        ConfigTablesLoader.LoadedConfig loaded = validate(root.toAbsolutePath().normalize());
        for (ConfigTableProvider provider : providers) {
            provider.install(loaded.tables());
        }
        lastSnapshotId = loaded.snapshotId();
        return summaryOf(loaded);
    }

    private String loadAndInstall(Path root) {
        ConfigTablesLoader.LoadedConfig loaded = validate(root);
        for (ConfigTableProvider provider : providers) {
            provider.install(loaded.tables());
        }
        lastSnapshotId = loaded.snapshotId();
        return summaryOf(loaded);
    }

    /**
     * 最近一次成功装载的快照标识（热更去重与日志对账用）。
     *
     * <p>空串 = 还没装过（文件模式或启动链未跑）。
     */
    public String lastSnapshotId() {
        return lastSnapshotId;
    }

    /** 读产物 + 跑业务规则；任何问题都抛，且**不安装**。 */
    private ConfigTablesLoader.LoadedConfig validate(Path root) {
        List<String> required = new ArrayList<>();
        for (ConfigTableProvider provider : providers) {
            required.addAll(provider.requiredTables());
        }

        ConfigTablesLoader.LoadedConfig loaded = ConfigTablesLoader.load(root, required);

        List<ConfigProblem> problems = new ArrayList<>();
        for (ConfigTableProvider provider : providers) {
            problems.addAll(provider.validate(loaded.tables()));
        }
        if (!problems.isEmpty()) {
            List<ConfigProblem> sorted = ConfigProblem.sorted(problems);
            StringBuilder detail = new StringBuilder();
            for (ConfigProblem problem : sorted) {
                detail.append(System.lineSeparator()).append("  ").append(problem.format());
            }
            throw new ConfigTableException("内容表的业务校验未通过：共 " + sorted.size()
                    + " 处，未安装任何表。" + detail);
        }
        return loaded;
    }

    private String summaryOf(ConfigTablesLoader.LoadedConfig loaded) {
        StringBuilder summary = new StringBuilder("snapshot=")
                .append(loaded.snapshotId(), 0, 12);
        for (ConfigTableProvider provider : providers) {
            String providerSummary = provider.summary(loaded.tables());
            if (!providerSummary.isBlank()) {
                summary.append("，").append(providerSummary);
            }
        }
        return summary.toString();
    }

    @Override
    public void destory() {
        for (ConfigTableProvider provider : providers) {
            provider.clear();
        }
    }
}
