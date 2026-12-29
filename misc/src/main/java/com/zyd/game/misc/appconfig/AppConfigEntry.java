package com.zyd.game.misc.appconfig;

import java.util.Locale;
import java.util.Set;

/**
 * <b>一条通用配置</b>：{@code app_config} 里的一行。
 *
 * <h2>两类 Scope 的区别（改之前先读 {@code docs/reference/config-strategy/ops-params.md} §9.3）</h2>
 * <ul>
 * <li>{@link Scope#ENV} —— <b>环境配置</b>：DEBUG 日志级别、慢查询阈值、采样率这类「运维/部署在意」的项。
 *     进程<b>启动期读一次</b>；改了要么走热更桥、要么<b>重启</b>（看 {@link #restartRequired()}）。</li>
 * <li>{@link Scope#BIZ} —— <b>业务通用配置</b>：活动开关、倍率、刷库间隔这类「策划/运营在意」的项。
 *     按周期刷新（30 秒）+ GM 通知即时刷新。</li>
 * </ul>
 * 两类放同一张表，是因为结构完全一样、差别只在生效方式；那是 {@code Scope} 与
 * {@link #restartRequired()} 两列能表达的属性。拆两张表只会多一个「这个键该放哪张」的判断点。
 *
 * <h2>为什么 {@link ValueType} 必须在数据里</h2>
 * {@code DEBUG=true} 被写成 {@code tru} 时，{@code Boolean.parseBoolean} 会<b>静默变成 false</b> ——
 * 表现是「以为开了、其实没开」。所以类型跟着值一起存，写入时按它校验并拒绝；
 * 读到非法值时读取方要<b>响亮失败</b>（指名是哪个键），不能静默用默认值。
 *
 * <h2>不能进这张表的东西</h2>
 * 凡「连库之前就要用」的项：日志框架初始级别、连接串、口令、TLS 证书路径、连接池上限、超时、端口。
 * 库挂了连这些配置都读不到，而它们恰恰是应对故障的。
 *
 * <p><b>并发</b>：不可变。
 */
public record AppConfigEntry(
        String env,
        Scope scope,
        String group,
        String key,
        String value,
        ValueType type,
        boolean restartRequired,
        String updatedBy,
        String reason,
        long updatedAtMs,
        long version) {

    /** 配置的作用域；决定「什么时候生效」。 */
    public enum Scope {

        /** 环境配置：启动期读，可能要重启。 */
        ENV,

        /** 业务通用配置：周期刷新 + 通知即时刷新。 */
        BIZ;

        /**
         * 宽松解析（GM 的 HTTP 参数用）。
         *
         * @param text 文本（大小写不敏感）
         * @return 对应作用域
         * @throws IllegalArgumentException 不是已知值（列出允许值，便于页面报错）
         */
        public static Scope parse(String text) {
            if (text == null || text.isBlank()) {
                throw new IllegalArgumentException("Scope 不能为空（ENV 或 BIZ）");
            }
            for (Scope scope : values()) {
                if (scope.name().equalsIgnoreCase(text.trim())) {
                    return scope;
                }
            }
            throw new IllegalArgumentException("Scope 只能是 ENV 或 BIZ，实际：" + text);
        }
    }

    /** 值的类型；写入时按它校验。 */
    public enum ValueType {

        /** 任意字符串（不校验）。 */
        STRING,
        /** 32 位整数。 */
        INT,
        /** 64 位整数（毫秒、时间戳用它）。 */
        LONG,
        /** 布尔：接受 true/false/1/0/yes/no/on/off（大小写不敏感）。 */
        BOOL;

        /** 解析时接受的布尔写法（写成别的会静默变 false，所以这里显式收口）。 */
        private static final Set<String> TRUTHY = Set.of("true", "1", "yes", "on");
        private static final Set<String> FALSY = Set.of("false", "0", "no", "off");

        /**
         * 宽松解析（GM 的 HTTP 参数用）。
         *
         * @param text 文本（大小写不敏感）
         * @return 对应类型
         * @throws IllegalArgumentException 不是已知值
         */
        public static ValueType parse(String text) {
            if (text == null || text.isBlank()) {
                return STRING;
            }
            for (ValueType type : values()) {
                if (type.name().equalsIgnoreCase(text.trim())) {
                    return type;
                }
            }
            throw new IllegalArgumentException("ValueType 只能是 STRING/INT/LONG/BOOL，实际：" + text);
        }

        /**
         * 校验一个值是否符合本类型。
         *
         * @param value 值（非 null）
         * @return 规范化后的值（BOOL 统一成 {@code true}/{@code false}，INT/LONG 去掉前导零）
         * @throws IllegalArgumentException 值不合法；消息里带期望格式
         */
        public String normalize(String value) {
            if (value == null) {
                throw new IllegalArgumentException("值不能是 null（空串是合法的 STRING）");
            }
            switch (this) {
                case STRING:
                    return value;
                case INT: {
                    int parsed;
                    try {
                        parsed = Integer.parseInt(value.trim());
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("要求 INT，实际：" + value);
                    }
                    return String.valueOf(parsed);
                }
                case LONG: {
                    long parsed;
                    try {
                        parsed = Long.parseLong(value.trim());
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("要求 LONG（毫秒/时间戳也是它），实际：" + value);
                    }
                    return String.valueOf(parsed);
                }
                case BOOL: {
                    String lower = value.trim().toLowerCase(Locale.ROOT);
                    if (TRUTHY.contains(lower)) {
                        return "true";
                    }
                    if (FALSY.contains(lower)) {
                        return "false";
                    }
                    // 这一条是这张表存在的主要理由：写成 tru 时 parseBoolean 会静默给 false。
                    throw new IllegalArgumentException("要求 BOOL（true/false/1/0/yes/no/on/off），实际：" + value);
                }
                default:
                    throw new IllegalStateException("未处理的类型：" + this);
            }
        }
    }

    public AppConfigEntry {
        if (env == null || env.isBlank()) {
            throw new IllegalArgumentException("环境名不能为空");
        }
        if (scope == null) {
            throw new IllegalArgumentException("Scope 不能为 null（ENV 或 BIZ）");
        }
        if (group == null) {
            group = "";
        }
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("键不能为空：" + env + "/" + scope);
        }
        if (value == null) {
            throw new IllegalArgumentException("值不能是 null（空串是合法的 STRING）：" + group + "." + key);
        }
        if (type == null) {
            type = ValueType.STRING;
        }
        if (updatedBy == null || updatedBy.isBlank()) {
            throw new IllegalArgumentException("必须记录是谁改的（没有 UpdatedBy 的配置无法追责）："
                    + group + "." + key);
        }
        if (reason == null) {
            reason = "";
        }
    }

    /** 供日志与报告用的标识：{@code scope/group.key}。 */
    public String id() {
        return scope + "/" + (group.isEmpty() ? "" : group + ".") + key;
    }

    /** 按 {@link #type()} 解析成布尔；类型不是 BOOL 时抛。 */
    public boolean boolValue() {
        requireType(ValueType.BOOL);
        return ValueType.BOOL.normalize(value).equals("true");
    }

    /** 按 {@link #type()} 解析成 int；类型不是 INT 时抛。 */
    public int intValue() {
        requireType(ValueType.INT);
        return Integer.parseInt(ValueType.INT.normalize(value));
    }

    /** 按 {@link #type()} 解析成 long；类型不是 LONG 时抛。 */
    public long longValue() {
        requireType(ValueType.LONG);
        return Long.parseLong(ValueType.LONG.normalize(value));
    }

    private void requireType(ValueType expected) {
        if (type != expected) {
            throw new IllegalStateException("键 " + id() + " 的类型是 " + type + "，不能按 " + expected + " 读");
        }
    }
}
