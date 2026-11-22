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
 * <h2>与已删除的旧实现的关系（2026-11-19）</h2>
 * 旧的外部 {@code KuStringUtil} 继承 {@code org.apache.commons.lang3.StringUtils}。
 * 本类保留了工程里<b>真正用到</b>的那几个方法（判空 / 相等 / 切分 / 拼接），语义逐条对齐
 * commons-lang3：{@code isEmpty} 是「null 或长度 0」，{@code split} 是「按字符集合切、相邻分隔符折叠、
 * 不 trim」，{@code join} 对元素调 {@code toString()}。其余几十个方法没有复制 —— 一次都没被调用过，
 * 却靠传递依赖把 commons-lang3 带进了每个模块。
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

    /** {@link #isEmpty(CharSequence)} 的否定；语义与 commons-lang3 的 {@code isNotEmpty} 一致。 */
    public static boolean isNotEmpty(CharSequence text) {
        return !isEmpty(text);
    }

    /** 空安全的字符串相等（两个 {@code null} 算相等）。 */
    public static boolean equals(CharSequence left, CharSequence right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null || left.length() != right.length()) {
            return false;
        }
        for (int i = 0; i < left.length(); i++) {
            if (left.charAt(i) != right.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 按<b>字符集合</b>切分（commons-lang3 {@code StringUtils.split} 语义）：
     * 分隔符集合里任一字符都算分隔；相邻分隔符折叠；<b>不 trim</b>；{@code null} 返回 {@code null}。
     *
     * <p><b>与 {@link #split2List} 的区别</b>：本方法的分隔参数是字符集合（{@code "-"} 只按减号切），
     * {@link #split2List} 用的是正则（{@code "|"} 要写成 {@code "\\|"}）。两者不能混用。
     */
    public static String[] split(String text, String separatorChars) {
        if (text == null) {
            return null;
        }
        if (text.isEmpty()) {
            return new String[0];
        }
        String separators = separatorChars == null ? " \t\n\r\f" : separatorChars;
        if (separators.isEmpty()) {
            return new String[]{text};
        }
        java.util.List<String> parts = new java.util.ArrayList<String>();
        int start = -1;
        for (int i = 0; i < text.length(); i++) {
            if (separators.indexOf(text.charAt(i)) >= 0) {
                if (start >= 0) {
                    parts.add(text.substring(start, i));
                    start = -1;
                }
            } else if (start < 0) {
                start = i;
            }
        }
        if (start >= 0) {
            parts.add(text.substring(start));
        }
        return parts.toArray(new String[0]);
    }

    /**
     * 按<b>正则</b>切分后转成 {@code List}（旧实现的 {@code split2List}）：不 trim、保留空项。
     *
     * @param text      原始文本；{@code null} 会抛 NPE（与 {@code String#split} 一致）
     * @param regex     正则分隔符（{@code "|"} 要转义）
     */
    public static java.util.List<String> split2List(String text, String regex) {
        return new java.util.ArrayList<String>(java.util.Arrays.asList(text.split(regex)));
    }

    /**
     * 按正则切分并解析成 {@code long} 列表：<b>非法项跳过</b>（旧实现 {@code splitAnd2Long} 的语义）。
     * 空串 / {@code null} 返回空列表。
     */
    public static java.util.List<Long> splitToLongs(String text, String regex) {
        java.util.List<Long> result = new java.util.ArrayList<Long>();
        if (isEmpty(text) || isEmpty(regex)) {
            return result;
        }
        for (String part : text.split(regex)) {
            try {
                result.add(Long.valueOf(part));
            } catch (NumberFormatException ignored) {
                // 与旧实现一致：跳过非法项，不整体失败（配置里常有人手写多余分隔符）
            }
        }
        return result;
    }

    /** 按正则切分并解析成 {@code int} 列表：<b>非法项跳过</b>。空串 / {@code null} 返回空列表。 */
    public static java.util.List<Integer> splitToInts(String text, String regex) {
        java.util.List<Integer> result = new java.util.ArrayList<Integer>();
        if (isEmpty(text) || isEmpty(regex)) {
            return result;
        }
        for (String part : text.split(regex)) {
            try {
                result.add(Integer.valueOf(part));
            } catch (NumberFormatException ignored) {
                // 同上
            }
        }
        return result;
    }

    /** 拼接（{@code null} 元素输出空串），语义与 commons-lang3 {@code join} 一致。 */
    public static String join(Iterable<?> values, String separator) {
        if (values == null) {
            return null;
        }
        String sep = separator == null ? "" : separator;
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Object value : values) {
            if (!first) {
                sb.append(sep);
            }
            if (value != null) {
                sb.append(value);
            }
            first = false;
        }
        return sb.toString();
    }

    /** 拼接，分隔符为单个字符。 */
    public static String join(Iterable<?> values, char separator) {
        return join(values, String.valueOf(separator));
    }

    /** 拼接数组。 */
    public static String join(Object[] values, String separator) {
        if (values == null) {
            return null;
        }
        return join(java.util.Arrays.asList(values), separator);
    }

    /** 拼接 {@code int[]}。 */
    public static String join(int[] values, String separator) {
        if (values == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                sb.append(separator);
            }
            sb.append(values[i]);
        }
        return sb.toString();
    }

    /** 拼接 {@code long[]}。 */
    public static String join(long[] values, String separator) {
        if (values == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                sb.append(separator);
            }
            sb.append(values[i]);
        }
        return sb.toString();
    }

    /** 拼接 {@code byte[]}（按十进制）。 */
    public static String join(byte[] values, String separator) {
        if (values == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                sb.append(separator);
            }
            sb.append(values[i]);
        }
        return sb.toString();
    }
}
