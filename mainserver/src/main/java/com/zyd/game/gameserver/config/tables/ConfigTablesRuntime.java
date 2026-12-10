package com.zyd.game.gameserver.config.tables;

import java.nio.file.Path;

/**
 * <b>内容表装载器的进程级入口</b>：让管理命令（{@code reload_tables}）能触发热更换快照。
 *
 * <h2>为什么需要它</h2>
 * 装载器由组合根 {@code ConfigInitialManager} 构造并放进启动链，那个列表是私有的；
 * 管理命令不该为了拿它去反射或复制一份装载逻辑。这里只保存<b>同一个实例</b>的引用，
 * 管理命令通过 {@link #reload(Path)} 调到它 —— 「谁负责装载」仍然只有一处。
 *
 * <h2>为什么是静态而不是注入</h2>
 * 与各 Catalog 同一判断：管理命令处理器由命令表在启动期一次性构造，没有注入链可走。
 * 静态引用在启动期写一次、之后只读，读路径无锁。
 *
 * <p><b>并发</b>：{@code initial} 是 {@code volatile}；{@link #reload(Path)} 本身由调用方串行化
 * （管理命令在会话 lane 上执行，同一条命令不会被并发触发两次；即便并发，装载器内部也是
 * 「校验完再原子替换」，最坏结果是后到的那份生效）。
 *
 * <p><b>边界</b>：只做「换内存里的快照」。把产物落盘到 {@code -Dcom.zyd.game.configDir}
 * 是管理命令的事（需要额外的文件操作与回滚），不在本类做。
 */
public final class ConfigTablesRuntime {

    private static volatile ConfigTablesInitial initial;

    /** 库来源；{@code null} = 文件模式（不能按 snapshotId 热更）。 */
    private static volatile ConfigSnapshotSource snapshotSource;

    private ConfigTablesRuntime() {
    }

    /**
     * 登记装载器（组合根在启动期调用一次）。
     *
     * <p>不拒绝重复调用：用例会构造多份装载器，而「谁最后装进去」在启动期是确定的。
     */
    public static void install(ConfigTablesInitial value) {
        install(value, null);
    }

    /**
     * 登记装载器与它的库来源。
     *
     * @param value  装载器
     * @param source 库来源；{@code null} = 文件模式
     */
    public static void install(ConfigTablesInitial value, ConfigSnapshotSource source) {
        initial = value;
        snapshotSource = source;
    }

    /** 注销（关闭链调用）。 */
    public static void uninstall() {
        initial = null;
        snapshotSource = null;
    }

    /** 是否已登记（= 组合根跑过）。 */
    public static boolean isAvailable() {
        return initial != null;
    }

    /**
     * 换一份快照（热更）。
     *
     * @param dir 新的产物目录（含 {@code manifest.jsonl}）
     * @return 人读摘要（快照标识 + 各表行数）
     * @throws IllegalStateException 组合根没跑过（装配错误）
     * @throws com.zyd.game.config.runtime.ConfigTableException 校验失败（旧快照保持不变）
     */
    public static String reload(Path dir) {
        return require().reload(dir);
    }

    /**
     * 按快照标识热更（库模式）：从库取该快照 → 落本地缓存 → 校验 → 原子替换。
     *
     * <p>这是 {@code reload.config} 带 {@code tablesSnapshotId} 时的落地入口。
     *
     * @param snapshotId 清单哈希
     * @return 人读摘要
     * @throws IllegalStateException 文件模式、或库里没有该快照
     */
    public static String applySnapshot(String snapshotId) {
        ConfigTablesInitial current = require();
        ConfigSnapshotSource source = snapshotSource;
        if (source == null) {
            throw new IllegalStateException("<ConfigTablesRuntime> 当前是文件模式（或未配置快照库），"
                    + "不能按 snapshotId 热更；请用 reload_tables <目录>");
        }
        Path dir = source.materialize(snapshotId);
        return current.reload(dir);
    }

    /** 最近一次成功装载的快照标识；空串 = 还没装过。 */
    public static String snapshotId() {
        ConfigTablesInitial current = initial;
        return current == null ? "" : current.lastSnapshotId();
    }

    private static ConfigTablesInitial require() {
        ConfigTablesInitial current = initial;
        if (current == null) {
            throw new IllegalStateException("<ConfigTablesRuntime> 装载器还没登记："
                    + "组合根 ConfigInitialManager 没跑，不能用 reload_tables");
        }
        return current;
    }

    /**
     * 只校验、不安装。
     *
     * @param dir 产物目录
     * @return 人读摘要
     * @throws IllegalStateException 组合根没跑过
     */
    public static String check(Path dir) {
        ConfigTablesInitial current = require();
        return current.check(dir);
    }

    /**
     * 本进程配置的产物目录（{@code -Dcom.zyd.game.configDir}，兼容旧名）。
     *
     * @return 目录；没配置返回 {@code null}
     */
    public static Path liveDir() {
        String dir = System.getProperty(ConfigTablesInitial.CONFIG_DIR_PROPERTY);
        if (dir == null || dir.isBlank()) {
            dir = System.getProperty(ConfigTablesInitial.LEGACY_CONFIG_DIR_PROPERTY);
        }
        return dir == null || dir.isBlank() ? null : Path.of(dir.trim()).toAbsolutePath().normalize();
    }
}
