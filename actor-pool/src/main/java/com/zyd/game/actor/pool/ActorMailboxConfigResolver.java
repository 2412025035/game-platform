package com.zyd.game.actor.pool;

/**
 * 依据 actorId 解析 mailbox 创建参数。我只在首次创建邮箱时问一次，之后的提交不再走它。
 * <p>
 * runtime 仅在 actor 首次创建邮箱时调用一次；解析失败或返回 null 时使用默认配置。
 */
@FunctionalInterface
public interface ActorMailboxConfigResolver {
    /**
     * 兜底解析器：我让它始终返回默认配置，用于"不需要按 actor 区分参数"的场景。
     */
    ActorMailboxConfigResolver DEFAULT = actorId -> ActorMailboxConfig.DEFAULT;

    /**
     * 解析 mailbox 创建参数。我允许返回 null：那表示"用 runtime 默认配置"，而不是"创建失败"。
     *
     * @return 可为 null，表示使用 runtime 默认配置。
     */
    ActorMailboxConfig resolve(String actorId);
}