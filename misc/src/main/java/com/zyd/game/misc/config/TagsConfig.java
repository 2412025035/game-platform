package com.zyd.game.misc.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * <b>一组标签的三个视图</b>：允许（allowed）/ 隐藏（hidden）/ 拒绝（deny）。
 *
 * <p><b>为什么三个而不是一个集合加标志位</b>：这三种语义在业务上是<b>互斥的判断</b>，而不是同一条规则的
 * 不同参数 —— {@code allowed} 里有的算"能用"，{@code hidden} 里有的算"存在但不显示"，
 * {@code deny} 里有的算"不能用且不显示"。合成一个 {@code Map<String, TagState>} 也能表达，
 * 但调用方每次都要先判状态，读起来像在解谜。
 *
 * <p><b>不可变</b>：三个集合在构造时复制成不可变视图，之后任何修改都会抛
 * {@link UnsupportedOperationException}。理由：这些对象来自配置表、会被多个线程读，
 * 可变集合一旦被某处 {@code add} 就变成"配置在运行期漂移"，而那种漂移没有日志。
 *
 * <p><b>解析</b>：配置里是分隔字符串（历史格式用 {@code "#"}，见 {@link #parse}）。
 * 空串 / {@code null} 解析成空集合；分隔符两侧的空项被忽略（{@code "a##b"} 等价于 {@code "a#b"}）——
 * 与借来实现一致，别"顺手改成严格模式"：配置里确实存在多余分隔符。
 *
 * <p><b>相等性</b>：按集合内容比较（不是按引用），因为它是配置快照的一部分 ——
 * 刷新后内容没变时，调用方可以据此跳过重建。
 */
public final class TagsConfig {

    /** 借来实现用的分隔符；改它等于让线上配置全部解析成空集合。 */
    public static final String SEPARATOR = "#";

    private static final TagsConfig EMPTY = new TagsConfig(
            Collections.<String>emptySet(), Collections.<String>emptySet(), Collections.<String>emptySet());

    private final Set<String> allowedTags;
    private final Set<String> hiddenTags;
    private final Set<String> denyTags;

    public TagsConfig(Collection<String> allowedTags, Collection<String> hiddenTags, Collection<String> denyTags) {
        this.allowedTags = immutableCopy(allowedTags);
        this.hiddenTags = immutableCopy(hiddenTags);
        this.denyTags = immutableCopy(denyTags);
    }

    /** 三个集合都空（配置里没填标签时用它，避免到处判 {@code null}）。 */
    public static TagsConfig empty() {
        return EMPTY;
    }

    /** 按 {@link #SEPARATOR} 解析三个标签串；{@code null} / 空串 → 空集合。 */
    public static TagsConfig parse(String allowed, String hidden, String deny) {
        return new TagsConfig(split(allowed), split(hidden), split(deny));
    }

    /**
     * 按分隔符拆成有序集合：保持配置里的书写顺序，去重，忽略空项。
     *
     * <p>为什么用 {@code LinkedHashSet}：诊断输出与用例断言需要稳定顺序；
     * 用 {@code HashSet} 会让同一条配置在不同 JVM 上打印出不同顺序，diff 全是噪音。
     */
    public static Set<String> split(String text) {
        if (text == null) {
            return Collections.emptySet();
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> result = new LinkedHashSet<String>();
        for (String part : trimmed.split(SEPARATOR)) {
            String tag = part.trim();
            if (!tag.isEmpty()) {
                result.add(tag);
            }
        }
        return Collections.unmodifiableSet(result);
    }

    public Set<String> getAllowedTags() {
        return allowedTags;
    }

    public Set<String> getHiddenTags() {
        return hiddenTags;
    }

    public Set<String> getDenyTags() {
        return denyTags;
    }

    /** 该标签是否可用：在 {@code allowed} 里，且不在 {@code deny} 里（{@code deny} 优先）。 */
    public boolean isAllowed(String tag) {
        return allowedTags.contains(tag) && !denyTags.contains(tag);
    }

    /** 该标签是否应当隐藏：在 {@code hidden} 或 {@code deny} 里。 */
    public boolean isHidden(String tag) {
        return hiddenTags.contains(tag) || denyTags.contains(tag);
    }

    private static Set<String> immutableCopy(Collection<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return Collections.emptySet();
        }
        List<String> copy = new ArrayList<String>(tags.size());
        for (String tag : tags) {
            if (tag != null) {
                copy.add(tag);
            }
        }
        return Collections.unmodifiableSet(new LinkedHashSet<String>(copy));
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof TagsConfig)) {
            return false;
        }
        TagsConfig that = (TagsConfig) other;
        return allowedTags.equals(that.allowedTags)
                && hiddenTags.equals(that.hiddenTags)
                && denyTags.equals(that.denyTags);
    }

    @Override
    public int hashCode() {
        return Objects.hash(allowedTags, hiddenTags, denyTags);
    }

    @Override
    public String toString() {
        return "TagsConfig{allowed=" + allowedTags + ", hidden=" + hiddenTags + ", deny=" + denyTags + '}';
    }
}
