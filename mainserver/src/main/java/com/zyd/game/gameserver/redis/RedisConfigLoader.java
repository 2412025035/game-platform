package com.zyd.game.gameserver.redis;

import com.zyd.game.gameserver.db.conf.ScopedConf;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.redis.RedisNodeSpec;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把资源库里的 Redis 配置读成 {@link RedisNodeSpec} 列表。
 *
 * <p><b>配置来源（与替换前的实现逐条一致）</b>：
 * <ul>
 *   <li>{@code redisSource/Source}：允许使用的节点类型（逗号分隔，如 {@code session,counter,cache}）；</li>
 *   <li>{@code SELECT AliasName, Urls FROM RedisSource WHERE IsUsing = 1}：节点别名与地址，
 *       别名形如 {@code session_redis1}，<b>前缀即用途</b>；</li>
 *   <li>{@code connPool} 段：按「用途 / 节点名」查连接池参数（{@code MaxTotal} / {@code MaxIdle} /
 *       {@code MaxWaitMillis} / {@code IsTestOnBorrow} / {@code IsStartReadFromSlave} /
 *       {@code ConnectionTimeout} / {@code SoTimeout}），通配行（{@code %/%}）提供默认值。</li>
 * </ul>
 * 三处都通过 {@link ScopedConf} 读取 —— 它负责「精确行优先、通配行兜底、按 appScope 过滤」
 * 这套语义，与 {@code resourceconf} 那张表共用同一套解析（2026-11-19 之前走的是外部
 * {@code ResourceConf}，退出 {@code dbconnector} 后换成自有实现，语义已逐项对照）。
 *
 * <p><b>故意不支持的两种配置（启动期失败，而不是悄悄降级）</b>：
 * <ol>
 *   <li>{@code Urls} 里有多于一个地址（主从 / 分片）：当前实现是单实例池。悄悄只连第一个会让键落到
 *       别的分片、读不到旧数据，而现象只是「缓存不命中」「锁不住」，从外部完全看不出来；</li>
 *   <li>{@code IsStartReadFromSlave=true}：没有实现从库读，配置成 true 时必须报错。</li>
 * </ol>
 *
 * <p><b>不读的配置</b>：{@code EnableMonitor} / {@code EnableLogCommandDetail} / {@code CommandDetailLogFile}
 * —— 命令级监控随外部 Redis 客户端模块一起退出（自有监控出口没有 Jedis 命令钩子），
 * 读它们只会让人以为「配了就生效」。
 *
 * <p><b>并发</b>：无状态工具类，可在启动线程任意调用。
 */
public final class RedisConfigLoader {

    private static final String CONF_NAME = "RedisResourceConf";
    private static final String TYPE_REDIS_SOURCE = "redisSource";
    private static final String TYPE_CONN_POOL = "connPool";

    private RedisConfigLoader() {
    }

    /**
     * 读取全部<b>允许使用</b>的节点。
     *
     * @param jdbc      资源库连接（{@code ResourceRoot.jdbc()}）
     * @param appScopes 本进程的应用范围（{@code ResourceRoot.appScopes()}）；<b>不能漏传</b> ——
     *                  漏了会让所有按应用范围配的行都不生效
     * @return 节点规格列表，顺序与 {@code RedisSource} 的返回顺序一致
     * @throws IllegalStateException 配置缺键、值不是数字、多地址、或要求主从读
     */
    public static List<RedisNodeSpec> load(Jdbc jdbc, String[] appScopes) {
        if (jdbc == null) {
            throw new IllegalArgumentException("<RedisConfigLoader> jdbc 不能为 null");
        }
        ScopedConf conf = ScopedConf.load(jdbc, appScopes, CONF_NAME);
        Set<String> supportedTypes = splitToSet(conf.getConfStringValue(TYPE_REDIS_SOURCE, "Source", "", null));

        List<RedisRow> rows = jdbc.query(
                "SELECT AliasName, Urls FROM redissource WHERE IsUsing = 1",
                rs -> new RedisRow(rs.getString("AliasName"), rs.getString("Urls")));
        List<RedisNodeSpec> specs = new ArrayList<>(rows.size());
        for (RedisRow row : rows) {
            if (!supportedTypes.contains(row.type())) {
                continue;
            }
            Map<String, String> params = conf.getConfMap(TYPE_CONN_POOL,
                    new String[]{row.type(), row.aliasName()});
            specs.add(toSpec(row, params));
        }
        return specs;
    }

    private static RedisNodeSpec toSpec(RedisRow row, Map<String, String> params) {
        String aliasName = row.aliasName();
        String urls = row.urls();
        if (urls == null || urls.trim().isEmpty()) {
            throw new IllegalStateException("<RedisConfigLoader> 节点没有配置地址（Urls 为空）：node=" + aliasName);
        }
        if (urls.indexOf(',') >= 0) {
            throw new IllegalStateException("<RedisConfigLoader> 节点配置了多个地址，当前实现只支持单实例：node="
                    + aliasName + " urls=" + urls
                    + "。改成单个 host:port，或先把「主从 / 分片」做出来"
                    + "（悄悄只连第一个会让键落到别的分片、读不到旧数据）");
        }
        String rawUrl = urls.trim();
        int slash = rawUrl.lastIndexOf('/');
        int database = 0;
        String hostPort = rawUrl;
        if (slash >= 0) {
            if (slash == rawUrl.length() - 1) {
                throw new IllegalStateException("<RedisConfigLoader> 节点地址带空逻辑库编号：node=" + aliasName
                        + " urls=" + urls + "；格式应为 host:port 或 host:port/db");
            }
            hostPort = rawUrl.substring(0, slash).trim();
            String dbText = rawUrl.substring(slash + 1).trim();
            try {
                database = Integer.parseInt(dbText);
            } catch (NumberFormatException e) {
                throw new IllegalStateException("<RedisConfigLoader> 节点地址的逻辑库编号不是整数：node="
                        + aliasName + " urls=" + urls, e);
            }
            if (database < 0) {
                throw new IllegalStateException("<RedisConfigLoader> 节点地址的逻辑库编号不能为负：node="
                        + aliasName + " urls=" + urls);
            }
        }
        int colon = hostPort.lastIndexOf(':');
        if (colon <= 0 || colon == hostPort.length() - 1) {
            throw new IllegalStateException("<RedisConfigLoader> 节点地址格式必须是 host:port 或 host:port/db：node="
                    + aliasName + " urls=" + urls);
        }
        String host = hostPort.substring(0, colon).trim();
        int port = parseInt(hostPort.substring(colon + 1).trim(), "Urls.port", aliasName);

        if (parseBoolean(params, "IsStartReadFromSlave", aliasName)) {
            throw new IllegalStateException("<RedisConfigLoader> 当前实现不支持从库读（IsStartReadFromSlave=true）：node="
                    + aliasName + "。改回 false，或先把主从读做出来");
        }
        return new RedisNodeSpec(aliasName, host, port, database,
                requireInt(params, "MaxTotal", aliasName),
                requireInt(params, "MaxIdle", aliasName),
                requireInt(params, "MaxWaitMillis", aliasName),
                parseBoolean(params, "IsTestOnBorrow", aliasName),
                requireInt(params, "ConnectionTimeout", aliasName),
                requireInt(params, "SoTimeout", aliasName));
    }

    private static int requireInt(Map<String, String> params, String key, String aliasName) {
        String raw = params.get(key);
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalStateException("<RedisConfigLoader> 资源库 redisresourceconf 缺少连接池参数：key="
                    + key + " node=" + aliasName + " 已有键=" + params.keySet()
                    + "。补一行 connPool 配置（通配行 %/% 也算）");
        }
        return parseInt(raw.trim(), key, aliasName);
    }

    private static int parseInt(String raw, String key, String aliasName) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("<RedisConfigLoader> 连接池参数不是整数：key=" + key
                    + " value=" + raw + " node=" + aliasName, e);
        }
    }

    /**
     * 与外部实现一致：缺键按 {@code false}（不是报错）。
     */
    private static boolean parseBoolean(Map<String, String> params, String key, String aliasName) {
        String raw = params.get(key);
        return raw != null && Boolean.parseBoolean(raw.trim());
    }

    private static Set<String> splitToSet(String raw) {
        Set<String> result = new LinkedHashSet<>();
        if (raw == null) {
            return result;
        }
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    /**
     * {@code RedisSource} 的一行；{@code type} 取别名前缀（{@code session_redis1} → {@code session}）。
     */
    private static final class RedisRow {

        private final String aliasName;
        private final String urls;
        private final String type;

        private RedisRow(String aliasName, String urls) {
            this.aliasName = aliasName;
            this.urls = urls;
            int underscore = aliasName.indexOf('_');
            this.type = underscore < 0 ? aliasName : aliasName.substring(0, underscore);
        }

        String aliasName() {
            return aliasName;
        }

        String urls() {
            return urls;
        }

        String type() {
            return type;
        }
    }
}
