package com.zyd.game.gameserver.user.mark;

import com.zyd.game.gameserver.user.User;

/**
 * 用户标记的入口：{@code needUpdateUserMark} 委托给 {@link UserMarkDao}；小号判断是恒 {@code false} 的空实现。
 */
public class UserMarkHandler {

    public static final UserMarkHandler INSTANCE = new UserMarkHandler();

    public boolean needUpdateUserMark(long userId) {
        return UserMarkDao.needUpdate(userId);
    }

    /**
     * 「这个账号是不是小号」——<b>恒 {@code false} 的空实现</b>，与迁移前一致。
     *
     * <p><b>为什么是占位而不是实现</b>：既有实现这一行就是 {@code return false;}
     * （2026-11-02 核对）。也就是说「小号判定」在原版就是**未实现**，不是迁移时丢的。
     * 原先还有一条 `UserMarkConfig` / `UserMarkConfigReader` / `UserMarkDefine` 的配置链
     * 声称能做这件事，但：① `UserMarkConfigReader.getConfig()` **零调用方**；
     * ② `UserModuleLifecycle` 里它的 `init()` 是注释状态（配置从未加载）；
     * ③ 本方法根本不查配置。所以那条链在 2026-11-02 的 S02 里被删掉
     * （快照在 `platform-results/2026-11-02_S02-cleanup/20-before-usermark-define/`）。
     *
     * <p><b>要真的实现它需要三步</b>：接线一个配置来源（`usermark.xml` 由谁提供、什么时候加载）、
     * 把判定规则接进来、并决定「哪些账号算小号」——<b>这三步都是产品/玩法决定</b>，
     * 所以这里保持空实现，并用 {@code UserData.IsAssistAccount} 把这个 {@code false} 持久化下来
     * （字段是既有契约，登录回包里也有 `isAssistAccount`）。
     *
     * <p><b>并发</b>：无状态。
     */
    public boolean isAssistAccount(User user) {
        return false;
    }

}
