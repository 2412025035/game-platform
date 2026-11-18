package com.zyd.game.misc.config;

import java.util.List;
import java.util.Objects;

/**
 * <b>一条"包状态"配置</b>：某个环境（{@code envId}）+ 某个包（{@code packageId}）+ 某个版本（{@code version}）
 * 下，哪些区服标签允许 / 隐藏 / 拒绝，以及这条配置当前是否生效。
 *
 * <p><b>不可变值对象</b>：所有字段 {@code final}，{@code equals} / {@code hashCode} 按内容比较。
 * 它来自 {@code PackageStateConfig} 表的一次快照，刷新时整体替换而不是原地改 ——
 * 原地改会让正在读它的线程看到"半新半旧"的组合（例如版本号已换、标签还是旧的）。
 *
 * <p><b>主键</b>：{@link #buildKey(int, String, String)} 拼出的字符串，格式 {@code envId_packageId_version}。
 * 这个格式与外部实现一致（分隔符是下划线），改它会让 {@code getPackageStateConfig(String)} 的调用方查不到。
 *
 * <p><b>注意 {@code packageId} 的类型</b>：数据库里那一列是 {@code int}，而本类与外部实现都按 {@code String} 承载。
 * 所以"包 id 是 12 还是 012"在字符串比较下是两条不同的配置 —— 入库时不要带前导零。
 */
public final class PackageStateConfig {

    /** 主键分隔符；与外部实现一致。 */
    public static final String KEY_SEPARATOR = "_";

    private final int envId;
    private final String packageId;
    private final String version;
    private final TagsConfig zoneTagsConfig;
    private final TagsConfig noticeTagsConfig;
    private final boolean using;

    public PackageStateConfig(int envId, String packageId, String version,
                              TagsConfig zoneTagsConfig, TagsConfig noticeTagsConfig, boolean using) {
        this.envId = envId;
        this.packageId = Objects.requireNonNull(packageId, "packageId");
        this.version = Objects.requireNonNull(version, "version");
        this.zoneTagsConfig = zoneTagsConfig == null ? TagsConfig.empty() : zoneTagsConfig;
        this.noticeTagsConfig = noticeTagsConfig == null ? TagsConfig.empty() : noticeTagsConfig;
        this.using = using;
    }

    /** 主键：{@code envId_packageId_version}。 */
    public static String buildKey(int envId, String packageId, String version) {
        return String.valueOf(envId) + KEY_SEPARATOR + packageId + KEY_SEPARATOR + version;
    }

    public String key() {
        return buildKey(envId, packageId, version);
    }

    public int getEnvId() {
        return envId;
    }

    public String getPackageId() {
        return packageId;
    }

    public String getVersion() {
        return version;
    }

    public TagsConfig getZoneTagsConfig() {
        return zoneTagsConfig;
    }

    public TagsConfig getNoticeTagsConfig() {
        return noticeTagsConfig;
    }

    /** 这条配置当前是否生效；只有生效的行才进缓存。 */
    public boolean isUsing() {
        return using;
    }

    /**
     * 从一行结果集读出一条配置。<b>按列序号</b>，列顺序由调用方的 SQL 决定
     * （见 {@code PackageStateConfigCache} 里的 {@code SELECT}）——
     * 这正是 {@code RowMapper} 建议用序号的理由：{@code SELECT *} 下按列名取会在加列时静默取错。
     */
    public static PackageStateConfig fromRow(List<String> row) {
        if (row == null || row.size() < 10) {
            throw new IllegalArgumentException("<PackageStateConfig> 一行至少要有 10 列，实际 " 
                    + (row == null ? "null" : String.valueOf(row.size())) + " 列");
        }
        return new PackageStateConfig(
                Integer.parseInt(trimToDefault(row.get(0), "0")),
                row.get(1),
                row.get(2),
                TagsConfig.parse(row.get(3), row.get(4), row.get(5)),
                TagsConfig.parse(row.get(6), row.get(7), row.get(8)),
                parseUsing(row.get(9)));
    }

    /**
     * 解析 {@code IsUsing} 列。
     *
     * <p><b>不能直接用 {@link Boolean#parseBoolean(String)}</b>：数据库里这一列是 {@code tinyint(4)}
     * （见 {@code server/db/20200217_182115/resource_struct.sql} 的建表语句），
     * JDBC 取字符串得到的是 {@code "1"} / {@code "0"}，而 {@code Boolean.parseBoolean("1")}
     * 返回 {@code false}。外部的实现用的是 {@code rs.getBoolean("IsUsing")}（对 {@code 1} 返回 true），
     * 所以这里必须把 {@code "1"} 认成 true，否则<b>所有行都不会进缓存</b> ——
     * 表现是"包状态配置配了没生效"，而且没有任何报错。
     *
     * <p>同时接受 {@code "true"}（忽略大小写）：若某套部署把列改成字符型 {@code varchar}，
     * {@code "true"} 也要能用。其余一切（含 {@code "0"} / {@code "yes"} / 空）都是 false ——
     * 与 {@code getBoolean} 的宽容度保持接近，不额外发明第三种真值。
     */
    private static boolean parseUsing(String raw) {
        String trimmed = trimToDefault(raw, "false");
        return "1".equals(trimmed) || "true".equalsIgnoreCase(trimmed);
    }

    private static String trimToDefault(String value, String defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? defaultValue : trimmed;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof PackageStateConfig)) {
            return false;
        }
        PackageStateConfig that = (PackageStateConfig) other;
        return envId == that.envId
                && using == that.using
                && packageId.equals(that.packageId)
                && version.equals(that.version)
                && zoneTagsConfig.equals(that.zoneTagsConfig)
                && noticeTagsConfig.equals(that.noticeTagsConfig);
    }

    @Override
    public int hashCode() {
        return Objects.hash(envId, packageId, version, zoneTagsConfig, noticeTagsConfig, using);
    }

    @Override
    public String toString() {
        return "PackageStateConfig{" + key() + ", using=" + using
                + ", zoneTags=" + zoneTagsConfig + ", noticeTags=" + noticeTagsConfig + '}';
    }
}
