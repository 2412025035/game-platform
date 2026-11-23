package com.zyd.game.misc.gameplayconfig;

/**
 * 一个配置族的<b>当前生效版本</b>：客户端比对的就是这一行。
 *
 * <p><b>为什么把它做成不可变记录而不是把 {@code ResultSet} 传出去</b>：版本行会被 GM 命令、
 * 登录链路、发布工具同时读到，而 {@code ResultSet} 绑在连接与事务上 —— 传出去就等于
 * 把「什么时候归还连接」这件事交给调用方，漏一次就是池耗尽。
 *
 * <p><b>{@code version = 0} 的含义是「从未发布」</b>，不是「版本 0 的内容」：
 * 首次发布一律从 1 开始。这个区别对客户端有用 —— 0 说明这族还没有内容，
 * 不应该拿它去和本地缓存比对（比对结果会是「不一致」，然后拉到空内容）。
 *
 * @param family      配置族（与库里的 {@code Family} 列同口径）
 * @param version     当前生效版本，由存储分配（每次成功发布 +1）
 * @param digest      该版本内容摘要（{@link GameplayConfigDigest} 的口径）；
 *                    用于识别「版本不同但内容相同」，以及发布时判定幂等
 * @param rowCount    该版本的条目数
 * @param operator    谁改的（账号 / 工单号）；空串表示不知道，不编造
 * @param diffSummary 改了什么（人读的一行，见 {@link GameplayConfigDiff#summary()}）
 * @param publishedAtMs 写入时刻（epoch 毫秒）
 */
public record GameplayConfigVersion(String family, long version, String digest, int rowCount,
                                    String operator, String diffSummary, long publishedAtMs) {

    public GameplayConfigVersion {
        family = family == null ? "" : family;
        digest = digest == null ? "" : digest;
        operator = operator == null ? "" : operator;
        diffSummary = diffSummary == null ? "" : diffSummary;
    }

    /** 这一族是否有过任何发布。 */
    public boolean published() {
        return version > 0;
    }

    /** 一行摘要，直接给 GM 命令与日志用。 */
    public String summary() {
        return "family=" + family + " version=" + version + " rows=" + rowCount
                + " operator=" + (operator.isEmpty() ? "n/a" : operator)
                + " publishedAtMs=" + publishedAtMs
                + (diffSummary.isEmpty() ? "" : " diff=" + diffSummary);
    }
}
