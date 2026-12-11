package com.zyd.game.gameserver.ops.ddl;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * <b>DDL 的作用范围</b>：分片库（玩家库 / 单元库）与单库（资源库 / 玩法配置 / GM / 战区）。
 *
 * <h2>为什么把单库也放进来</h2>
 * 分片库的清单只能从实例上扫出来（库随开服 / 合服增加），而单库的库名是固定的
 * （{@code resource} / {@code platform_config} / …）。两者看起来不是一类问题，但对
 * {@link DdlBatchMain} 来说它们要回答的是同一个问题：<b>「这一份幂等脚本该往哪些库执行」</b>。
 * 分成两个工具会让「怎么跑 DDL」有两套命令、两套报告格式；合并成一个 {@code --scope}
 * 之后，脚本组织方式（{@code game-platform/db/schema/*.sql}）与执行入口都只有一套。
 *
 * <h2>为什么单库仍然要写 scope</h2>
 * 单库模式下<b>库名不猜</b>：脚本里虽然常有 {@code USE `platform_item`}，但「这一次要动哪个库」
 * 必须由人显式说出来。否则把 {@code 12-platform-item.sql} 传给 {@code --scope=config} 时，
 * 工具会先切到 {@code platform_config} 再被脚本里的 {@code USE} 改道 ——
 * 报告写的是 config、实际改的是 item，这种「看起来对、改错库」是最难发现的错误。
 * 现在执行器会拒绝这种改道（{@code USE} 目标与 scope 给出的库不一致时当场失败，
 * 见 {@link JdbcDdlStatementRunner}）；分片范围则仍按库名正则过滤。
 *
 * <h2>为什么分片库用「库名正则」而不是读 {@code ZoneConfig} / {@code ZoneUnit} 推清单</h2>
 * 库是<b>物理</b>存在的东西，而配置可能滞后（刚开的服还没写进资源库、刚合掉的单元还没删）。
 * 以「实例上实际存在的库名」为准，才能回答「这一批实例上还有哪些库没建表」。
 * 资源库只用来提供<b>实例地址与账号</b>。
 *
 * <p><b>前缀为什么是这两个</b>：{@code user_z} 与 {@code zone_u} 是 Stage 3 / Stage 4 定下的命名
 * （见 {@code UserDbRouteTable#defaultAlias} 与 {@code ZoneDbRouter}）。改命名要同步改这里，
 * 否则工具会「什么都没匹配到」并拒绝执行（不会静默跑 0 个库）。
 *
 * <p><b>并发</b>：枚举 + 不可变 {@link Pattern} / 不可变列表，可被任意线程共享。
 */
public enum DdlScope {

    /** 玩家资产库：{@code user_z<zoneId>}（分片）。 */
    USER("user", Pattern.compile("user_z\\d+"), List.of()),

    /** 服共有资产库：{@code zone_u<unitId>}（分片）。 */
    ZONE("zone", Pattern.compile("zone_u\\d+"), List.of()),

    /** 分片库两者都要（<b>不含</b>单库，保持原有语义）。 */
    ALL("all", Pattern.compile("(?:user_z|zone_u)\\d+"), List.of()),

    /** 资源库：实例地址 / 库组 / 区服目录的唯一真源。 */
    RESOURCE("resource", null, List.of("resource")),

    /** 玩法配置库（含运营参数表）：{@code platform_config}。 */
    CONFIG("config", null, List.of("platform_config")),

    /** GM 管理库（审计 + 发放受理 + 邮件 outbox）：{@code platform_gm}。 */
    GM("gm", null, List.of("platform_gm")),

    /** 战区发布库：{@code platform_warzone}。 */
    WARZONE("warzone", null, List.of("platform_warzone"));

    private final String cliValue;

    /** 分片库的库名正则；{@code null} = 单库（库名见 {@link #databases}）。 */
    private final Pattern databasePattern;

    /** 单库模式下的固定库名；分片模式为空列表。 */
    private final List<String> databases;

    DdlScope(String cliValue, Pattern databasePattern, List<String> databases) {
        this.cliValue = cliValue;
        this.databasePattern = databasePattern;
        this.databases = List.copyOf(databases);
    }

    /** 命令行取值（{@code user} / {@code zone} / {@code all} / {@code resource} / {@code config} / …）。 */
    public String cliValue() {
        return cliValue;
    }

    /**
     * 是否是分片库范围（需要先扫实例找库）。
     *
     * <p>{@code true} 时计划由 {@link DdlTargetDiscovery#discover(DdlScope)} 生成；
     * {@code false} 时库名由 {@link #databases()} 给出，实例来自命令行给的连接。
     */
    public boolean isSharded() {
        return databasePattern != null;
    }

    /**
     * 单库模式下的库名（只读）；分片模式返回空列表。
     *
     * <p>返回值<b>不是</b>「实例上存在哪些库」—— 它只说明「这个 scope 对应哪个物理库」。
     * 库不存在时执行期会在 {@code setCatalog} 失败，那是明确的错误，不会被当成「没事可做」。
     */
    public List<String> databases() {
        return databases;
    }

    /**
     * 库名是否属于本范围（<b>完整匹配</b>：{@code user_z12_backup} 不算）。
     *
     * <p>单库模式只认 {@link #databases()} 里的名字：{@code platform_item} 属于 {@code ITEM}，
     * 不属于 {@code CONFIG} —— 这条让「按库名判断归属」的调用方（分片扫描、测试）得到一致答案；
     * 单库执行期的改道拦截见 {@link JdbcDdlStatementRunner}。
     */
    public boolean matches(String database) {
        if (database == null) {
            return false;
        }
        if (databasePattern != null) {
            return databasePattern.matcher(database).matches();
        }
        return databases.contains(database);
    }

    /**
     * 分片范围是否接受这个分片前缀（{@code user_z} / {@code zone_u}）。
     *
     * <p>{@link #ALL} 两个都接受；单库范围一个都不接受（返回 {@code false}）。
     * 与 {@link #matches(String)} 共用同一个正则，避免「前缀校验」与「库名校验」两套说法。
     */
    public boolean acceptsShardToken(String token) {
        if (databasePattern == null || token == null) {
            return false;
        }
        return databasePattern.matcher(token + "0").matches();
    }

    /**
     * 解析命令行取值。
     *
     * @throws IllegalArgumentException 取值不合法（消息里列出允许值）
     */
    public static DdlScope parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("<DdlScope> --scope 不能为空：允许 " + allowedValues());
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (DdlScope scope : values()) {
            if (scope.cliValue.equals(normalized)) {
                return scope;
            }
        }
        throw new IllegalArgumentException("<DdlScope> 不认识的 --scope=" + value + "：允许 " + allowedValues());
    }

    /** 允许的取值（错误消息与用法共用，避免两处漂移）。 */
    public static String allowedValues() {
        StringBuilder values = new StringBuilder();
        for (DdlScope scope : values()) {
            if (values.length() > 0) {
                values.append(" / ");
            }
            values.append(scope.cliValue);
        }
        return values.toString();
    }
}
