package com.zyd.game.misc.key;

/**
 * <b>计数器 key 的构造器</b>：自有实现（2026-11-11），不再依赖借来的
 * {@code com.cokutau.common.utils.KuArrayUtil} / {@code KuStringUtil}，也不再引用
 * {@code com.cokutau.game.pjc5.misc.constant.KeyBuilder}。
 *
 * <p><b>为什么必须逐字节一致</b>：它拼出来的是 Redis 计数器 key，形如
 * {@code 2_dot_<身份证>}、{@code 244_<userId>}。拼错一个分隔符或顺序，写入与读取就落在两个不同的键上
 * —— 计数看起来「归零」，而两条日志都不报错。所以语义按借来版反编译结果 1:1 复刻，
 * 并由 {@code BorrowedConstantParityTest} 用相同入参比对两者的输出。
 *
 * <p><b>语义</b>（与借来版一致）：
 * <ul>
 *   <li>构造：{@code args} 为空 → 前缀就是 {@code keyPrefix}；否则 {@code keyPrefix + 分隔符 + join(args)}；</li>
 *   <li>{@link #buildKey(Object...)}：无参 → 返回前缀；有参 → {@code 前缀 + (分隔符 + 每个参数)}；</li>
 *   <li>默认分隔符是 {@code "_"}；三参构造可以换（本模块目前没人用）。</li>
 * </ul>
 *
 * <p><b>并发</b>：不可变对象（两个字段都是 {@code final}），可安全共享；{@code CounterKeys} 里的
 * 常量都是 {@code static final}，在类初始化时建好。
 *
 * <p><b>边界</b>：只拼字符串，<b>不做</b>校验、不转义、不加命名空间前缀。参数里的 {@code null}
 * 会拼成 {@code "null"}（与借来版一致），由调用方保证参数非空。
 */
public final class KeyBuilder {

    private static final String DEFAULT_SEPARATOR = "_";

    private final String keyPrefix;

    private final String separator;

    public KeyBuilder(String keyPrefix) {
        this(keyPrefix, null, DEFAULT_SEPARATOR);
    }

    public KeyBuilder(String keyPrefix, Object[] params0) {
        this(keyPrefix, params0, DEFAULT_SEPARATOR);
    }

    public KeyBuilder(String keyPrefix, Object[] params0, String separator) {
        this.keyPrefix = isEmpty(params0) ? keyPrefix : keyPrefix + separator + join(params0, separator);
        this.separator = separator;
    }

    /** 按入参拼出最终 key；无参时返回构造时算好的前缀。 */
    public String buildKey(Object... params) {
        if (isEmpty(params)) {
            return keyPrefix;
        }
        StringBuilder builder = new StringBuilder(32).append(keyPrefix);
        join(builder, params);
        return builder.toString();
    }

    /** 构造时算好的前缀（不含后续入参）；只给比对用例与诊断用。 */
    public String key() {
        return keyPrefix;
    }

    private void join(StringBuilder builder, Object[] params) {
        if (isEmpty(params)) {
            return;
        }
        for (int i = 0; i < params.length; i++) {
            builder.append(separator).append(params[i]);
        }
    }

    private static String join(Object[] params, String separator) {
        if (isEmpty(params)) {
            return "";
        }
        StringBuilder builder = new StringBuilder(32);
        for (int i = 0; i < params.length; i++) {
            if (i > 0) {
                builder.append(separator);
            }
            builder.append(params[i]);
        }
        return builder.toString();
    }

    private static boolean isEmpty(Object[] params) {
        return params == null || params.length == 0;
    }
}
