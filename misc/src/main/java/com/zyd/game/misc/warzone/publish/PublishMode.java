package com.zyd.game.misc.warzone.publish;

/**
 * 发布的<b>意图</b>：是正常换期，还是替换一份已经发布/已经生效的权威内容。
 *
 * <p><b>为什么需要这个区分</b>（2026-11-04 用户要求「允许在生效期间强行修改，但这个选项要慎重」）：
 * 如果只是「新起点晚于上一版起点就放行」，那么**任何一次误操作都会把当前这一期切成两段**
 * （前半期用 v1、后半期用 v2），而发布记录里看不出这是有意的还是手滑。
 * 把「强改」做成显式意图之后：
 * <ul>
 *   <li>{@link #NORMAL} 只允许正常换期；命中「同期重发 / 起点落在当前窗口内」时<b>直接拒绝</b>并说明；</li>
 *   <li>{@link #FORCE} 明确表示「我知道这会替换掉一份已发布的内容」，实现必须放行并<b>留痕</b>；</li>
 *   <li>自动周期发布（{@code PeriodicPublisher}）<b>永远只用 NORMAL</b> —— 自动路径不该有强改能力。</li>
 * </ul>
 *
 * <p><b>「必须 FORCE」的判据</b>（用户 2026-11-04 选定）：
 * 当前最新版本与请求的 {@code periodKey} <b>相同</b>，<b>或</b>新版本起点落在当前版本的生效窗口内。
 * 这样「把提前发布的未来版本改掉」也算强改 —— 它同样是替换一份已经对外宣告过的权威内容。
 */
public enum PublishMode {

    /** 正常换期：新周期的起点在当前版本之后。 */
    NORMAL,

    /** 强制替换：同期重发，或新起点落在当前生效窗口内（会把当前这一期切成两段）。 */
    FORCE;

    /**
     * 这次发布是否在<b>替换一份已发布的权威内容</b>（因此必须 {@link #FORCE}）。
     *
     * <p><b>判据</b>（用户 2026-11-04 选定，两个存储实现共用这一处，避免口径漂移）：
     * <ol>
     *   <li><b>周期键相同</b> —— 同一期再来一版，无论是改已生效的当前期，还是改提前发布好的未来期；</li>
     *   <li><b>新起点落在上一版的<b>显式</b>生效区间内部</b> —— 典型是「一个版本跨了多期（循环时间类）」，
     *       现在要在中途换掉它。</li>
     * </ol>
     *
     * <p><b>为什么 {@code previousToMs == -1} 不算「落在窗口内」</b>：{@code -1} 表示「直到下一个版本」，
     * 它的终点由<b>下一次正常发布</b>决定 —— 把正常的后继版本判成强改，会让调度器每次换期都失败
     * （2026-11-04 实测：`ConsumerParityTest` 14 条全红，就是这条写错导致的）。
     *
     * @param previousPeriodKey 当前最新版本的周期键
     * @param previousFromMs    当前最新版本的生效起点
     * @param previousToMs      当前最新版本的生效终点；{@code -1} = 开放终点
     * @param newPeriodKey      本次发布的周期键
     * @param newFromMs         本次发布的生效起点
     */
    public static boolean replacesPublishedContent(String previousPeriodKey, long previousFromMs,
                                                   long previousToMs, String newPeriodKey, long newFromMs) {
        if (previousPeriodKey.equals(newPeriodKey)) {
            return true;
        }
        return previousToMs != -1 && newFromMs > previousFromMs && newFromMs < previousToMs;
    }
}
