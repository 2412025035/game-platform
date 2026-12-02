package com.zyd.game.misc.mail.retention;

/**
 * <b>候选邮件的状态拆分</b>：清理前先让操作者看清「要删的都是些什么」。
 *
 * <p>三类的含义：
 * <ul>
 *   <li>{@code claimed} —— 已领取（玩家已经拿到附件）；</li>
 *   <li>{@code withdrawn} —— 已撤回（GM 收回，玩家没拿到）；</li>
 *   <li>{@code unclaimed} —— 既没领也没撤，纯过期（玩家错过了）。</li>
 * </ul>
 * 三者之和理论上等于 {@code total}；若不等，说明库里有状态列被手工改过的行
 * （例如同时写了领取与撤回时刻），那时应当先查数据，而不是直接删。
 *
 * <p><b>并发</b>：不可变值对象。
 *
 * @param total     候选总数
 * @param claimed   其中已领取的
 * @param withdrawn 其中已撤回的
 * @param unclaimed 其中既未领取也未撤回的
 */
public record RetentionCounts(long total, long claimed, long withdrawn, long unclaimed) {

    public RetentionCounts {
        if (total < 0 || claimed < 0 || withdrawn < 0 || unclaimed < 0) {
            throw new IllegalArgumentException("计数不能为负：total=" + total + " claimed=" + claimed
                    + " withdrawn=" + withdrawn + " unclaimed=" + unclaimed);
        }
    }
}
