/**
 * <b>玩家状态（封禁类）</b>：{@code UserPlayState} 表的只读视图与"是否生效"的判定。
 *
 * <p><b>为什么在 {@code user} 下而不是 {@code misc}</b>：它按 {@code userId} 分库查表，
 * 依赖用户库组（{@code DbManager}）—— 那是游戏服的资源装配。公共层（{@code misc}）不持有连接、
 * 也不认识 {@code DbManager}（见 {@code misc/module-info.java}）。将来 GM 后台也要用时，
 * 把"判定"那半（{@link com.zyd.game.gameserver.user.playstate.OwnerPlayState}）搬去 {@code misc}，
 * 查询这半留在各自进程。
 *
 * <p><b>与外部 {@code misc.playstate} 的差异</b>：只搬了读路径（枚举 / 记录 / 集合 / 查询 / 服务入口），
 * 写路径（加秒、减秒、永久、清除、操作日志）<b>没有搬</b> —— 平台内零调用点。
 * 这不是"以后再说"的托词：搬空壳会让人以为"封禁能力已经在了"，而实际调用时会抛
 * {@code NoSuchMethodError}（外部 jar 里没有对应方法）。
 *
 * <p><b>三条不许改的口径</b>：
 * <ol>
 *   <li>{@code PlayState} 的 id 逐字保留（0 / 1 / 3）—— 它写在库里、也被 GM 按数字下发；</li>
 *   <li>{@code isEffective()} 用<b>库时间</b>（SQL {@code NOW()}）判定，不是本机时钟；</li>
 *   <li>区间左闭右开：到期那一刻即失效。</li>
 * </ol>
 */
package com.zyd.game.gameserver.user.playstate;