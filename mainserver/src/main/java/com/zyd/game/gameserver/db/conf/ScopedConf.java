package com.zyd.game.gameserver.db.conf;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.zyd.game.jdbc.Jdbc;

/**
 * 资源库配置表（{@code resourceconf} 一类）的<b>优先级解析</b>：三层嵌套
 * {@code ConfType → Scopes → ConfKey → ConfValue}，外加一维<b>应用范围过滤</b>（{@code AppScopes}）。
 *
 * <p><b>定位</b>：用自有实现取代外部数据库访问层的第一片。
 * 既有实现把「读表」与「解析」写在一起；本类<b>只做解析</b>，行由调用方给（{@link ConfRow}），
 * 于是它可以脱离数据库单测。
 *
 * <p><b>规则</b>（前三条与外部实现一致，第四条是<b>有意修复</b>，见下一段）：
 * <ol>
 *   <li><b>通配</b>：{@code %} 与空串都等于「不限」，并且<b>尾部通配会被裁掉</b>
 *       （{@code %/%} 与 {@code %} 是同一个键）；</li>
 *   <li><b>单值查找</b>：从「自身」到「最宽」逐级找，<b>第一个非空就返回</b>（{@code self2max}）；</li>
 *   <li><b>整表查找</b>：从「最宽」到「自身」逐级合并，<b>更具体的覆盖更宽的</b>
 *       （{@code max2self} + {@code putAll}）；</li>
 *   <li><b>应用范围过滤</b>：行的 {@code AppScopes} 与调用方的应用范围做<b>前缀匹配</b>
 *       （行里的通配匹配任意值），并且<b>应用范围更具体的行优先于通配行</b>。</li>
 * </ol>
 *
 * <p><b>为什么第 4 条与外部实现不一样（有意修复，不是抄漏）</b>：外部实现把「行 {@code ConfScopes}
 * + 行 {@code AppScopes}」拼成一个元组，把「查询 {@code ConfScopes} + 调用方应用范围」拼成另一个元组，
 * 然后<b>按长度逐位比较</b>。于是查找时只会从右往左逐位放宽（先放宽应用范围，再放宽配置范围），
 * 而基线里所有按应用范围配的行都是「{@code ConfScopes} 全通配 + {@code AppScopes} 具体」
 * （例如 {@code db / %/% / mainserver / enableJdbcMonitor=true}）—— 这种形状<b>永远生成不出来</b>，
 * 所以 {@code AppScopes} 这一列在外部实现下等于<b>完全无效</b>。
 *
 * <p><b>修复的后果（S4 切换时必须处理）</b>：基线里唯一一条 {@code AppScopes=mainserver} 的行是
 * {@code db/enableJdbcMonitor=true}，而本项目的 {@code Resource_AppScopes} 就是 {@code mainserver}。
 * 修复后这行<b>会真的生效</b>，于是 {@code enableJdbcMonitor} 变 {@code true} ——
 * 而 {@code jdbcmonitor} / {@code p6spy} 已在 2026-11-18 退出，建池期会抛
 * 「没有任何驱动能处理这个 URL」。这是<b>期望的响亮失败</b>（配置说监控开、能力却不在），
 * 但切换前必须先做决定：把该行改成 {@code false}，或让自有实现在启动期明确报错并指名库组。
 *
 * <p><b>并发</b>：构造后不可变（内部 Map 不再修改）；可安全共享。
 */
public final class ScopedConf {

    private static final String SEPARATOR = "/";
    private static final String WILDCARD = "%";

    /** 表名白名单（见 {@link #load}）。 */
    private static final Pattern TABLE_NAME = Pattern.compile("[A-Za-z0-9_]+");

    private final String[] arrStrAppScopes;

    /** 按「应用范围具体度」从高到低排列：越具体越先查。 */
    private final List<AppScopeLayer> layers;

    private ScopedConf(String[] appScopes, List<AppScopeLayer> layers) {
        this.arrStrAppScopes = normalize(appScopes == null ? new String[0] : appScopes);
        this.layers = layers;
    }

    /**
     * 用一批「已从表里读出来的行」构建。
     *
     * @param appScopes 调用方的应用范围（{@code ResourceRoot} 里的 {@code arrStrAppScopes}，
     *                  即 {@code Resource_AppScopes} 按 {@code /} 切分）；<b>不能漏传</b> ——
     *                  传空会让所有「按应用范围配置」的行都不生效
     * @param rows      每行五个原始列（只做 trim，不做其它处理；{@code null} 当空列表）
     */
    public static ScopedConf fromRows(String[] appScopes, List<ConfRow> rows) {
        Map<List<String>, AppScopeLayer> layerByAppScopes = new LinkedHashMap<List<String>, AppScopeLayer>();
        if (rows != null) {
            for (ConfRow row : rows) {
                String[] rowAppScopes = normalize(split(row.appScopes()));
                List<String> key = Arrays.asList(rowAppScopes);
                AppScopeLayer layer = layerByAppScopes.get(key);
                if (layer == null) {
                    layer = new AppScopeLayer(rowAppScopes);
                    layerByAppScopes.put(key, layer);
                }
                layer.setData(split(row.confScopes()), row.confType, row.confKey, row.confValue);
            }
        }
        List<AppScopeLayer> layers = new ArrayList<AppScopeLayer>(layerByAppScopes.values());
        // 越具体越靠前：单值查找「第一个命中就返回」，整表查找反向合并。
        layers.sort((a, b) -> Integer.compare(b.specificity(), a.specificity()));
        return new ScopedConf(appScopes, layers);
    }

    /**
     * 直接从一个配置表读出来并解析。
     *
     * <p><b>为什么要这个方法</b>：配置表不止 {@code resourceconf} 一张 —— Redis 的配置在
     * {@code RedisResourceConf}，列名与语义完全相同。原来每个消费方各写一遍
     * {@code SELECT ConfType, ConfScopes, AppScopes, ConfKey, ConfValue FROM ...}，
     * 退出外部构件时就成了两处要同步改的 SQL。收敛到这里之后，「表怎么读」只有一处。
     *
     * <p><b>表名为什么必须是常量而不是拼 SQL</b>：这里要把表名拼进 SQL（列名固定、表名可变），
     * 所以先按 {@code [A-Za-z0-9_]} 校验，通不过直接抛 —— 表名来自代码常量，
     * 但校验挡住的是「以后有人把配置值/外部输入传进来」那条路。
     *
     * @param jdbc      资源库连接
     * @param appScopes 调用方的应用范围（见 {@link #fromRows}）
     * @param table     配置表名，只能是 {@code [A-Za-z0-9_]+}
     * @throws IllegalArgumentException 表名含非法字符
     */
    public static ScopedConf load(Jdbc jdbc, String[] appScopes, String table) {
        if (jdbc == null) {
            throw new IllegalArgumentException("<ScopedConf> jdbc 不能为 null");
        }
        if (table == null || !TABLE_NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("<ScopedConf> 表名只允许字母/数字/下划线：table=" + table);
        }
        List<ConfRow> rows = jdbc.query(
                "SELECT ConfType, ConfScopes, AppScopes, ConfKey, ConfValue FROM " + table,
                rs -> new ConfRow(rs.getString("AppScopes"), rs.getString("ConfType"),
                        rs.getString("ConfScopes"), rs.getString("ConfKey"), rs.getString("ConfValue")));
        return fromRows(appScopes, rows);
    }

    /**
     * 取一整段配置（例如 {@code connPool}）：更具体的应用范围、更具体的配置范围都覆盖更宽的。
     *
     * @param confType         配置类型（表里的 {@code ConfType}）
     * @param arrStrConfScopes 调用方要查的范围（表里的 {@code ConfScopes} 维度），可为 {@code null}
     */
    public Map<String, String> getConfMap(String confType, String[] arrStrConfScopes) {
        Map<String, String> out = new HashMap<String, String>();
        Scopes<String> scopes = toScopes(arrStrConfScopes);
        // layers 是「具体 → 通配」，所以从末尾往前合并，让具体的覆盖通配的。
        for (int i = layers.size() - 1; i >= 0; i--) {
            AppScopeLayer layer = layers.get(i);
            if (layer.appliesTo(arrStrAppScopes)) {
                layer.getConfMap(scopes, confType, out);
            }
        }
        return out;
    }

    /**
     * 取一个单值：先按「应用范围最具体优先」，再在命中层里按「配置范围自身 → 最宽」找第一个非空。
     *
     * @param defaultValue 找不到时返回它（不是抛异常 —— 资源库配置大量依赖默认值）
     */
    public String getConfStringValue(String confType, String confKey, String defaultValue, String[] arrStrConfScopes) {
        Scopes<String> scopes = toScopes(arrStrConfScopes);
        for (AppScopeLayer layer : layers) {
            if (!layer.appliesTo(arrStrAppScopes)) {
                continue;
            }
            String value = layer.getConfValue(scopes, confType, confKey);
            if (value != null) {
                return value;
            }
        }
        return defaultValue;
    }

    public Boolean getConfBooleanValue(String confType, String confKey, Boolean defaultValue, String[] arrStrConfScopes) {
        String value = getConfStringValue(confType, confKey, null, arrStrConfScopes);
        return value == null ? defaultValue : Boolean.valueOf(value);
    }

    public Integer getConfIntegerValue(String confType, String confKey, Integer defaultValue, String[] arrStrConfScopes) {
        String value = getConfStringValue(confType, confKey, null, arrStrConfScopes);
        return value == null ? defaultValue : Integer.valueOf(value);
    }

    private static String[] split(String raw) {
        return raw == null ? new String[0] : raw.trim().split(SEPARATOR);
    }

    /** {@code %} 与空串都算「不限」（{@code null}），并裁掉尾部的不限。 */
    private static String[] normalize(String[] scopes) {
        String[] result = scopes == null ? new String[0] : Arrays.copyOf(scopes, scopes.length);
        int end = 0;
        for (int i = 0; i < result.length; i++) {
            if (WILDCARD.equals(result[i]) || (result[i] != null && result[i].isEmpty())) {
                result[i] = null;
            }
            if (result[i] != null) {
                end = i + 1;
            }
        }
        return Arrays.copyOf(result, end);
    }

    private static Scopes<String> toScopes(String[] arrScopes) {
        return new Scopes<String>(normalize(arrScopes));
    }

    /**
     * 资源库配置的一行（<b>原始列值</b>，未 trim、未切分）。
     *
     * <p>用值对象而不是 {@code ResultSet}：解析逻辑因此可以脱离数据库单测，
     * 也就不用为了「测优先级」去连一个库。
     */
    public static final class ConfRow {

        private final String appScopes;
        private final String confType;
        private final String confScopes;
        private final String confKey;
        private final String confValue;

        public ConfRow(String appScopes, String confType, String confScopes, String confKey, String confValue) {
            this.appScopes = appScopes;
            this.confType = confType;
            this.confScopes = confScopes;
            this.confKey = confKey;
            this.confValue = confValue;
        }

        /** 表里的 {@code AppScopes}（如 {@code %} 或 {@code mainserver}）。 */
        public String appScopes() {
            return appScopes;
        }

        /** 表里的 {@code ConfType}（如 {@code connPool} / {@code redisSource}）。 */
        public String confType() {
            return confType;
        }

        /** 表里的 {@code ConfScopes}（如 {@code %/%} 或 {@code user/%}）。 */
        public String confScopes() {
            return confScopes;
        }

        /** 表里的 {@code ConfKey}。 */
        public String confKey() {
            return confKey;
        }

        /** 表里的 {@code ConfValue}。 */
        public String confValue() {
            return confValue;
        }
    }

    /** 一组「应用范围完全相同」的行；层内再按 {@code ConfType → Scopes → Key} 组织。 */
    private static final class AppScopeLayer {

        private final String[] appScopes;

        private final Map<String, ScopedConfMap> confTypeToMap = new HashMap<String, ScopedConfMap>();

        AppScopeLayer(String[] appScopes) {
            this.appScopes = appScopes;
        }

        /** 具体度 = 非通配元素的个数（越具体越优先）。 */
        int specificity() {
            int count = 0;
            for (String scope : appScopes) {
                if (scope != null) {
                    count++;
                }
            }
            return count;
        }

        /**
         * 本层是否适用于调用方的应用范围：<b>前缀匹配</b>，行里的通配匹配任意值。
         *
         * <p>例：行 {@code [mainserver]} 对调用方 {@code [mainserver]}、{@code [mainserver, legacy]} 都成立；
         * 对 {@code [test]} 不成立。
         */
        boolean appliesTo(String[] callerScopes) {
            if (appScopes.length > callerScopes.length) {
                return false;
            }
            for (int i = 0; i < appScopes.length; i++) {
                if (appScopes[i] == null) {
                    continue;
                }
                if (!appScopes[i].equals(callerScopes[i])) {
                    return false;
                }
            }
            return true;
        }

        void setData(String[] confScopes, String confType, String confKey, String confValue) {
            ScopedConfMap scopedConfMap = confTypeToMap.get(confType);
            if (scopedConfMap == null) {
                scopedConfMap = new ScopedConfMap();
                confTypeToMap.put(confType, scopedConfMap);
            }
            scopedConfMap.setData(toScopes(confScopes), confKey, confValue);
        }

        void getConfMap(Scopes<String> scopes, String confType, Map<String, String> out) {
            ScopedConfMap scopedConfMap = confTypeToMap.get(confType);
            if (scopedConfMap != null) {
                scopedConfMap.getConfMap(scopes, out);
            }
        }

        String getConfValue(Scopes<String> scopes, String confType, String confKey) {
            ScopedConfMap scopedConfMap = confTypeToMap.get(confType);
            return scopedConfMap == null ? null : scopedConfMap.getConfValue(scopes, confKey);
        }
    }

    private static final class ScopedConfMap {

        private final Map<Scopes<String>, ConfMap> scopesToConfMap = new HashMap<Scopes<String>, ConfMap>();

        void setData(Scopes<String> scopes, String confKey, String confValue) {
            ConfMap confMap = scopesToConfMap.get(scopes);
            if (confMap == null) {
                confMap = new ConfMap();
                scopesToConfMap.put(scopes, confMap);
            }
            confMap.setData(confKey, confValue);
        }

        /** 从最宽到自身逐级合并：更具体的覆盖更宽的。 */
        void getConfMap(Scopes<String> scopes, Map<String, String> out) {
            for (Scopes<String> s : scopes.max2self()) {
                ConfMap confMap = scopesToConfMap.get(s);
                if (confMap != null) {
                    confMap.getDatas(out);
                }
            }
        }

        /** 从自身到最宽逐级找：第一个非空就返回。 */
        String getConfValue(Scopes<String> scopes, String confKey) {
            for (Scopes<String> s : scopes.self2max()) {
                ConfMap confMap = scopesToConfMap.get(s);
                if (confMap != null) {
                    String confValue = confMap.getData(confKey);
                    if (confValue != null) {
                        return confValue;
                    }
                }
            }
            return null;
        }
    }

    private static final class ConfMap {

        private final Map<String, String> confMap = new HashMap<String, String>();

        void setData(String confKey, String confValue) {
            confMap.put(confKey, confValue);
        }

        void getDatas(Map<String, String> out) {
            out.putAll(confMap);
        }

        String getData(String confKey) {
            return confMap.get(confKey);
        }
    }
}
