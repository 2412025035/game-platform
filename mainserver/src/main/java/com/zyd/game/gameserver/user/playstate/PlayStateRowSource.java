package com.zyd.game.gameserver.user.playstate;

import java.util.List;

/**
 * <b>状态记录的只读来源</b>（端口）：把"怎么查库"与"怎么判定生效"分开。
 *
 * <p><b>为什么需要这个端口</b>：生效判定（{@link OwnerPlayState#isEffective()}、
 * 5 秒刷新节流、查不到时的占位）全部与数据库无关，应该能在没有库的机器上被测到；
 * 真正碰 JDBC 的实现只有 {@link JdbcPlayStateRowSource} 一个类。
 *
 * <p><b>契约</b>：
 * <ul>
 *   <li>返回该玩家<b>所有</b>状态行（可能为空列表，<b>不返回 {@code null}</b>）；</li>
 *   <li>每行的 {@code nowTime} 必须是<b>读库那一刻的库时间</b>（SQL {@code NOW()}），
 *       不是调用方传进来的本机时间 —— 见 {@link OwnerPlayState} 的类注释；</li>
 *   <li>失败必须抛异常，<b>不允许返回空列表冒充"没有封禁"</b>：那等于一次连库抖动就把封禁放开了。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现必须可被多线程同时调用。
 */
public interface PlayStateRowSource {

    /** 查某个玩家的全部状态行；没有记录时返回空列表。 */
    List<OwnerPlayState> select(long ownerId);
}