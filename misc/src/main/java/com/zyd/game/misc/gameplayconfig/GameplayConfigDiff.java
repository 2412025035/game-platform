package com.zyd.game.misc.gameplayconfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 两次发布之间的<b>变化量</b>：新增几条、删除几条、改了几条，以及最多 5 个键名做样例。
 *
 * <p><b>为什么它比「摘要变了」有用</b>：摘要只能回答「内容变没变」。运维看到版本号涨了、
 * 内容却以为没改时，需要的是「到底动了哪几条」—— 否则只能去翻备份库对比，
 * 而那通常发生在已经出问题的时候。
 *
 * <p><b>为什么样例只留 5 个</b>：这一行会写进 {@code gameplay_config_version.DiffSummary}
 * （{@code VARCHAR(512)}）并出现在 GM 应答里。留全量会让「改了一个大表」的发布让这一行过大，
 * 而人真正要看的是「动了哪几类键」—— 具体条目去看内容本身。
 *
 * <p><b>键的排序</b>：样例按键升序取前 5 个（不是按 {@code HashMap} 的迭代顺序）——
 * 否则同一份变化两次发布会给出不同样例，看起来像「又变了」。
 *
 * <p><b>并发</b>：不可变（{@code sampleKeys} 构造时复制并冻结）。
 */
public record GameplayConfigDiff(int added, int removed, int changed, List<String> sampleKeys) {

    /** 样例上限：超过就只留前 {@value #SAMPLE_LIMIT} 个键名。 */
    public static final int SAMPLE_LIMIT = 5;

    /** 「什么都没变」。 */
    public static final GameplayConfigDiff EMPTY = new GameplayConfigDiff(0, 0, 0, List.of());

    public GameplayConfigDiff {
        sampleKeys = sampleKeys == null ? List.of() : List.copyOf(sampleKeys);
    }

    /**
     * 对比两份内容。
     *
     * <p><b>{@code before} 里查不到键就算新增，查到但值不同就算修改</b>：
     * 库里的 {@code Value} 是 {@code NOT NULL}，所以「值是 {@code null}」只可能来自调用方漏填，
     * 这里按「新增」处理（不抛）—— 校验在 {@link GameplayConfigPublisher}，本类只算差异。
     *
     * @param before 上一版本内容；空表表示首次发布
     * @param after  本次发布的内容
     */
    public static GameplayConfigDiff between(Map<String, String> before, Map<String, String> after) {
        Map<String, String> oldEntries = before == null ? Map.of() : before;
        Map<String, String> newEntries = after == null ? Map.of() : after;

        int added = 0;
        int changed = 0;
        List<String> touched = new ArrayList<String>();
        for (Map.Entry<String, String> entry : newEntries.entrySet()) {
            String oldValue = oldEntries.get(entry.getKey());
            if (oldValue == null) {
                added++;
                touched.add(entry.getKey());
            } else if (!oldValue.equals(entry.getValue())) {
                changed++;
                touched.add(entry.getKey());
            }
        }
        int removed = 0;
        for (String key : new TreeSet<String>(oldEntries.keySet())) {
            if (!newEntries.containsKey(key)) {
                removed++;
                touched.add(key);
            }
        }
        if (added == 0 && removed == 0 && changed == 0) {
            return EMPTY;
        }
        Collections.sort(touched);
        List<String> samples = touched.size() <= SAMPLE_LIMIT
                ? touched : new ArrayList<String>(touched.subList(0, SAMPLE_LIMIT));
        return new GameplayConfigDiff(added, removed, changed, samples);
    }

    /** 是否没有任何变化。 */
    public boolean isEmpty() {
        return added == 0 && removed == 0 && changed == 0;
    }

    /** 变化总条数（新增 + 删除 + 修改）。 */
    public int total() {
        return added + removed + changed;
    }

    /**
     * 一行摘要，形如 {@code +2 -1 ~3 keys=a,b,c}；没有变化时是空串（不是 {@code "+0 -0 ~0"}，
     * 那种串会让人以为「有一次发布，只是没改东西」）。
     */
    public String summary() {
        if (isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder(64);
        text.append('+').append(added).append(" -").append(removed).append(" ~").append(changed);
        if (!sampleKeys.isEmpty()) {
            text.append(" keys=").append(String.join(",", sampleKeys));
            if (total() > sampleKeys.size()) {
                text.append("…");
            }
        }
        return text.toString();
    }
}
