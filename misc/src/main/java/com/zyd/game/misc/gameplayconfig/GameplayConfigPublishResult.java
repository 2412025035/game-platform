package com.zyd.game.misc.gameplayconfig;

/**
 * 一次发布的结果。
 *
 * <p><b>为什么要区分 {@link Outcome#PUBLISHED} 与 {@link Outcome#UNCHANGED}</b>：
 * 两者都不是错误，但对运维的含义完全相反 —— 前者是「版本号涨了，客户端会拉到新内容」，
 * 后者是「内容和当前版本一模一样，什么都没写」。把它们折成同一个「成功」，
 * 运维就无法判断「我这次发布到底生效了没有」，只能去查库。
 *
 * <p><b>不变量</b>：{@code outcome=UNCHANGED} 时 {@code version == previousVersion}，
 * 且库里<b>没有</b>任何写入（幂等命中不涨版本号）。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param family          配置族
 * @param previousVersion 发布前的版本（首次发布为 0）
 * @param version         发布后的当前版本（{@code UNCHANGED} 时等于 {@code previousVersion}）
 * @param rowCount        本次内容的条目数
 * @param outcome         结果
 * @param diff            与上一版本相比的变化（首次发布时是「全部新增」）
 * @param digest          本次内容的摘要
 */
public record GameplayConfigPublishResult(String family, long previousVersion, long version, int rowCount,
                                          Outcome outcome, GameplayConfigDiff diff, String digest) {

    /** 发布结果。 */
    public enum Outcome {
        /** 写了新版本（版本号 +1）。 */
        PUBLISHED,
        /** 内容与当前版本完全相同：<b>没有写任何东西</b>，版本号未变。 */
        UNCHANGED
    }

    public GameplayConfigPublishResult {
        outcome = outcome == null ? Outcome.PUBLISHED : outcome;
        diff = diff == null ? GameplayConfigDiff.EMPTY : diff;
        digest = digest == null ? "" : digest;
    }

    /** 是否真的写了新版本。 */
    public boolean published() {
        return outcome == Outcome.PUBLISHED;
    }

    /** 一行摘要，给 GM 应答与日志用。 */
    public String summary() {
        if (!published()) {
            return "family=" + family + " version=" + version + " rows=" + rowCount
                    + " unchanged（内容与当前版本相同，未写库）";
        }
        String diffText = diff.summary();
        return "family=" + family + " version=" + previousVersion + "->" + version
                + " rows=" + rowCount + (diffText.isEmpty() ? "" : " " + diffText);
    }
}
