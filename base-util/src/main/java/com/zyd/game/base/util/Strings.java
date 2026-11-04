package com.zyd.game.base.util;

/**
 * 字符串判空的<b>唯一口径</b>：{@code null} 与空串算空，空白串（只含空格/制表/换行）<b>不算</b>空。
 *
 * <h2>为什么把这条口径单独写成一个类</h2>
 * 判空看起来是小事，但「空白算不算空」在配置解析里会直接改变行为：
 * 一个配成 {@code "   "} 的值，按「空」处理等于让该项退回默认值，按「非空」处理等于把三个空格
 * 当成端口号/主机名去用。两种做法都说得通，混着用就会出现「这里当空、那里不当空」的不一致。
 * 所以本工程只认这一处口径，需要区分时显式调 {@link #isBlank(CharSequence)}。
 *
 * <h2>与已删除的旧实现的关系</h2>
 * 那个旧类继承 {@code org.apache.commons.lang3.StringUtils}，其 {@code isEmpty} 的语义与
 * {@link #isEmpty(CharSequence)} 完全一致（{@code null} 或长度为 0）。本类只保留那一条语义，
 * 没有复制其余几十个方法 —— 那些方法在本工程里一次都没被调用过，却靠传递依赖
 * 把 commons-lang3 带进了每个模块。
 *
 * <p>
 * 并发约定：全部是纯静态函数，无状态，可在任意线程并发调用。
 */
public final class Strings {

    private Strings() {
    }

    /**
     * 是否为空：{@code null} 或长度为 0。
     * <p>
     * <b>空白串返回 {@code false}</b>（{@code "   "} 不算空）。需要把空白也算空时用
     * {@link #isBlank(CharSequence)} —— 这两个方法分开存在，就是为了让调用点必须做一次显式选择。
     *
     * @param text 待判定文本，可为 {@code null}
     * @return {@code null} 或空串返回 {@code true}
     */
    public static boolean isEmpty(CharSequence text) {
        return text == null || text.length() == 0;
    }

    /**
     * 是否为空或只含空白字符（按 {@link Character#isWhitespace(char)} 判定）。
     *
     * @param text 待判定文本，可为 {@code null}
     * @return {@code null}、空串或全空白返回 {@code true}
     */
    public static boolean isBlank(CharSequence text) {
        if (text == null) {
            return true;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isWhitespace(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 去掉首尾空白；结果为空（含全空白）时返回 {@code null}。
     * <p>
     * 这个「空 → {@code null}」的收敛是为了让调用方只需要判一次 {@code null}，
     * 而不是「非 null 且非空」两个条件 —— 后者在配置解析里被漏判过一次，
     * 表现是把空白当成有效值传给了下游。
     *
     * @param text 原始文本，可为 {@code null}
     * @return 去空白后的文本；入参为 {@code null} 或去空白后为空时返回 {@code null}
     */
    public static String trimToNull(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
