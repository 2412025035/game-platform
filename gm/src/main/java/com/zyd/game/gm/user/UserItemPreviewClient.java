package com.zyd.game.gm.user;

/**
 * 向<b>用户所有者</b>要一份发放预览的出口（{@code user.item.preview}，只读演算）。
 *
 * <p>与 {@link UserItemClient}（库存快照）分开：预览回答的是「这笔发放执行下去会怎样、
 * 依据的是哪一版物品定义」，而快照只回答「现在有什么」。审批要用前者：
 * 审批人冻结的必须是「当时那版定义」，否则同一 defineId 在审批后被改了上限或规则，
 * 载荷摘要不变，双人控制就被绕过了。
 *
 * <p><b>实现方必须遵守</b>：拿不到预览就抛，不要返回一个空的摘要 —— 空摘要会与
 * 「定义确实变了」混淆，而它的失败方向必须是「不审批 / 不派发」。
 */
public interface UserItemPreviewClient {

    /**
     * 预览一次发放。
     *
     * @param userId 目标用户（调用方已保证为正）
     * @param reason 变更原因
     * @param items  物品（至少一项）
     * @return 预览结论（含 {@code definitionDigest}、缓存实例与修订）
     * @throws UserItemUnavailableException 未配置对端、对端不可达、对端拒绝或超时
     */
    UserItemPreviewView preview(long userId, String reason, java.util.List<GmItemCommand.Row> items);
}
