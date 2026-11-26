package com.zyd.game.gm.user;

/**
 * 查用户物品快照的出口。
 *
 * <p><b>为什么要接口</b>：控制器只该知道「去问所有者要一份快照，拿不到就报错」。
 * 有了接口，控制器的三种结果（成功 / 未配置 / 对端不可达）能在没有网络的地方被测到 ——
 * 而这三条正是最容易写错的地方：把「没读到」写成「空背包」是这类页面的经典事故。
 *
 * <p><b>实现方必须遵守</b>：<b>读不到就抛</b>，不要返回空列表。
 * 空列表在业务上表示「这个用户没有物品行」，两者混起来会让故障看起来像正常数据。
 */
public interface UserItemClient {

    /**
     * 取快照。
     *
     * @param userId 目标用户（调用方已保证为正）
     * @return 快照；{@code rows} 可能为空（表示没有物品行）
     * @throws UserItemUnavailableException 未配置对端、对端不可达、对端拒绝或超时
     */
    UserItemView snapshot(long userId);
}
