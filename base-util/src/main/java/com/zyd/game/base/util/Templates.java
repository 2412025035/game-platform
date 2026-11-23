package com.zyd.game.base.util;

import java.util.Map;

/**
 * 极简文本模板：把 {@code ${name}} 替换成给定值。
 *
 * <p><b>为什么需要它</b>：日志分表名是<b>运行时</b>算出来的（{@code UserMonitorLogs20261119}），
 * 而建表 / 插入 SQL 是常量。旧实现用一个外部模板类做这件事（还带表达式求值那一整套），
 * 本工程只用到「按名字替换」这一种，所以只保留这一点。
 *
 * <p><b>语义（与旧实现对齐的部分）</b>：
 * <ul>
 *   <li>占位符形如 {@code ${name}}，名字里不允许出现 {@code }}；</li>
 *   <li>找不到名字时<b>原样保留</b>（不抛、不替换成空）—— 静默替换成空会让
 *       {@code CREATE TABLE `${TableName}`} 变成建一张名字为空的表；</li>
 *   <li>不支持的表达式（例如 {@code ${expr:...}}）同样原样保留，不会误吞。</li>
 * </ul>
 *
 * <p><b>并发</b>：纯静态函数，无状态。
 */
public final class Templates {

    private Templates() {
    }

    /**
     * 渲染模板。
     *
     * @param text   模板文本，可为 {@code null}（返回 {@code null}）
     * @param values 变量表；缺失的变量原样保留
     */
    public static String render(String text, Map<String, String> values) {
        if (text == null || text.indexOf("${") < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int index = 0;
        while (index < text.length()) {
            int start = text.indexOf("${", index);
            if (start < 0) {
                out.append(text, index, text.length());
                break;
            }
            int end = text.indexOf('}', start + 2);
            if (end < 0) {
                out.append(text, index, text.length());
                break;
            }
            out.append(text, index, start);
            String name = text.substring(start + 2, end);
            String value = values == null ? null : values.get(name);
            if (value == null) {
                out.append(text, start, end + 1);
            } else {
                out.append(value);
            }
            index = end + 1;
        }
        return out.toString();
    }
}
