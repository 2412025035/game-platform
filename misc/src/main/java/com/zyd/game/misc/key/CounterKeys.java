package com.zyd.game.misc.key;

/**
 * <b>计数器 key 前缀</b>：自有实现（2026-11-11），取代借来的
 * {@code com.cokutau.game.pjc5.misc.constant.CounterKeys}。
 *
 * <p><b>只收录本模块真正用到的 5 个前缀</b>（借来版有 ~60 个，其余在本模块零引用）。
 * 前缀值是 Redis key 的第一段，<b>必须与借来版逐字节一致</b>：
 * 抄错一个数字就意味着「线上已有的计数读不到」，而且不会报错。
 * 值是通过反射调借来版 {@code key()} 取出来的，不是手抄；
 * 校验见 {@code BorrowedConstantParityTest#counterKeysMatchBorrowed}。
 *
 * <p><b>要新增前缀时</b>：从借来版取真实值（`KeyBuilder.key()`），再补进本类与比对用例 ——
 * 不要按顺序猜数字（{@code 0 / 2 / 64 / 153 / 244} 之间没有规律）。
 *
 * <p><b>边界</b>：这里只有前缀与拼接，不含任何业务语义；键的维度（userId / idCard / 日期）
 * 由调用方给。同一个前缀下的不同维度用不同的第二段（例：{@code 2_dot} / {@code 2_aet}）。
 */
public class CounterKeys {

    /** 测试账号：account -> accountId（配置库，{@code 0_<account>}）。 */
    public static final KeyBuilder TEST_ACCOUNT = new KeyBuilder("0");

    /** 防沉迷：第二段区分当日在线 / 账号体验 / 设备体验（{@code 2_<维度>[_<键>]}）。 */
    public static final KeyBuilder ADDICTION = new KeyBuilder("2");

    /** 用户标记（小号判定 / 每日登录计数）。 */
    public static final KeyBuilder USER_MARK = new KeyBuilder("64");

    /** 账号首次登录标记。 */
    public static final KeyBuilder USER_FIRST_LOGIN = new KeyBuilder("153");

    /** 用户累计在线秒数。 */
    public static final KeyBuilder USER_TOTAL_ONLINE_SECONDS = new KeyBuilder("244");

    private CounterKeys() {
    }

    /**
     * 通用 {@code String.format} 包装：新增计数器键且<b>不需要</b>前缀语义时用它。
     *
     * <p>注意与 {@link KeyBuilder#buildKey(Object...)} 的区别：这里走 {@code String.format}（要写
     * {@code %s} 占位符），{@code KeyBuilder} 走「分隔符 + 参数」拼接。两者拼出的键不同，
     * 不要混用 —— 混用的后果是同一个计数器写到两个键上。
     */
    public static String buildKey(String format, Object... args) {
        return String.format(format, args);
    }

}
