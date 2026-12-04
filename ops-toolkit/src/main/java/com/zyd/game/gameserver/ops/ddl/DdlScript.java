package com.zyd.game.gameserver.ops.ddl;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * <b>一份要执行的 SQL 脚本</b>：内容 + 名字 + <b>目标库</b>。
 *
 * <h2>目标库为什么写在文件名上</h2>
 * 脚本里不再写 {@code USE}（那会让「报告写 user_z7、实际改的是另一个库」且不报错）。
 * 目标库是文件名的一部分：{@code [NN-]<target>.<kind>.sql}，例如
 * {@code 13-platform_gm.schema.sql}、{@code 20-user_z.schema.sql}、{@code 90-external/user.schema.sql}。
 * <ul>
 *   <li>{@code target} 取「目标段」（有两位序号时去掉序号前缀），到第一个 {@code .} 为止；</li>
 *   <li>{@code server} = 不切库（只建库的 {@code 00-server.create-databases.sql}）；</li>
 *   <li>{@code user_z} / {@code zone_u} = <b>分片</b>：每个匹配 {@code <token><数字>} 的库各执行一遍；</li>
 *   <li>其余必须是库名（标识符形状）。</li>
 * </ul>
 * {@code kind} 是闭集（{@code create-databases} / {@code schema} / {@code local-overlay} / {@code fixture}）：
 * 写错种类与写错目标一样会当场失败，多一道守卫。
 *
 * <h2>为什么还要 {@link #ofExplicit}</h2>
 * sql-console 的 DDL 页是「粘贴 SQL 文本」而不是给文件，没有文件名可解析 ——
 * 那种路径的目标库由 {@code --scope} 决定，显式传进来。
 *
 * <p><b>并发</b>：不可变 record。
 *
 * @param name    脚本名（报告里用它定位；文件场景就是文件名）
 * @param text    脚本内容（可以含注释；语句切分由 {@link SqlStatementSplitter} 做）
 * @param target  目标库：{@code null} = 不切库；分片时是前缀（{@code user_z} / {@code zone_u}）
 * @param sharded {@code true} = 分片脚本（每个匹配的库执行一遍）
 */
public record DdlScript(String name, String text, String target, boolean sharded) {

    /** 已知的脚本种类（闭集：写错当场失败）。 */
    public static final Set<String> KNOWN_KINDS =
            Set.of("create-databases", "schema", "local-overlay", "fixture");

    /** 分片前缀：与 {@link DdlScope} 的正则同源。 */
    public static final String SHARD_USER = "user_z";

    /** 分片前缀：与 {@link DdlScope} 的正则同源。 */
    public static final String SHARD_ZONE = "zone_u";

    /** 「不切库」的目标名（只出现在文件名里，不是真实库名）。 */
    public static final String TARGET_SERVER = "server";

    public DdlScript {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("<DdlScript> name 不能为空（报告要用它定位失败脚本）");
        }
        Objects.requireNonNull(text, "text");
        if (sharded && (target == null || !isShardToken(target))) {
            throw new IllegalArgumentException("<DdlScript> 分片脚本的 target 必须是 " + SHARD_USER
                    + " / " + SHARD_ZONE + "：" + target);
        }
        if (!sharded && target != null && !target.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("<DdlScript> target 必须是库名（字母数字下划线）：" + target);
        }
    }

    /** 是否是「不切库」的脚本（只建库）。 */
    public boolean serverTarget() {
        return target == null;
    }

    /**
     * 该脚本是否要在 {@code database} 上执行。
     *
     * <p>{@code server} 目标永远返回 {@code false}：它只由建库工具在「未选库」的连接上跑，
     * 不属于任何单库/分片批处理。
     */
    public boolean appliesTo(String database) {
        if (database == null || target == null) {
            return false;
        }
        if (sharded) {
            return database.matches(java.util.regex.Pattern.quote(target) + "\\d+");
        }
        return target.equals(database);
    }

    /**
     * 从文件名解析目标：{@code [NN-]<target>.<kind>.sql}。
     *
     * <p>序号可选：有就用于排序（{@code 05-resource.schema.sql}），没有就按目录内文件名排序
     * （{@code 90-external/user.schema.sql} —— 一个库一个文件，彼此没有先后依赖）。
     *
     * @param fileName 文件名（不含目录）
     * @param text     脚本内容
     * @throws IllegalArgumentException 文件名不符合约定（缺目标段 / 缺种类段 / 种类不认识）
     */
    public static DdlScript ofFile(String fileName, String text) {
        if (fileName == null || !fileName.toLowerCase(Locale.ROOT).endsWith(".sql")) {
            throw new IllegalArgumentException("<DdlScript> 脚本文件名必须以 .sql 结尾：" + fileName);
        }
        String stem = fileName.substring(0, fileName.length() - 4);
        String rest = stem;
        int dash = stem.indexOf('-');
        if (dash > 0 && stem.substring(0, dash).matches("\\d{2}")) {
            rest = stem.substring(dash + 1);
        }
        int dot = rest.indexOf('.');
        if (dot <= 0 || dot == rest.length() - 1) {
            throw new IllegalArgumentException("<DdlScript> 文件名必须是 [NN-]<target>.<kind>.sql：" + fileName
                    + "（例如 13-platform_gm.schema.sql、user.schema.sql；kind ∈ " + KNOWN_KINDS + "）");
        }
        String targetToken = rest.substring(0, dot);
        String kind = rest.substring(dot + 1);
        if (!KNOWN_KINDS.contains(kind)) {
            throw new IllegalArgumentException("<DdlScript> 不认识的脚本种类「" + kind + "」：" + fileName
                    + "（允许：" + KNOWN_KINDS + "）");
        }
        if (TARGET_SERVER.equals(targetToken)) {
            return new DdlScript(fileName, text, null, false);
        }
        if (isShardToken(targetToken)) {
            return new DdlScript(fileName, text, targetToken, true);
        }
        return new DdlScript(fileName, text, targetToken, false);
    }

    /** 显式指定目标（没有文件名可解析时用：sql-console 的 DDL 页）。 */
    public static DdlScript ofExplicit(String name, String text, String target, boolean sharded) {
        return new DdlScript(name, text, target, sharded);
    }

    /** 是否是可分片的前缀（{@code user_z} / {@code zone_u}）。 */
    public static boolean isShardToken(String token) {
        return SHARD_USER.equals(token) || SHARD_ZONE.equals(token);
    }
}
