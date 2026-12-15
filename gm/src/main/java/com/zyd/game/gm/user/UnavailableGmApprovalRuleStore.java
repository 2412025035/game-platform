package com.zyd.game.gm.user;

import java.util.List;

/**
 * <b>管理库不可用时的审批规则占位存储</b>：读取与写入都抛 {@link UserItemUnavailableException}。
 *
 * <p>fail-closed：规则读不出来就拒绝新的物品写操作，绝不回退成「空规则 + 免审批」；
 * 规则写不进去也明确 503，而不是假装导入成功。
 */
final class UnavailableGmApprovalRuleStore implements GmApprovalRuleStore {

    @Override
    public List<GmApprovalRule> findAll() {
        throw UnavailableGmItemApprovalStore.unavailable();
    }

    @Override
    public List<GmApprovalRule> replaceAll(List<GmApprovalRule.Draft> rules, String updatedBy, long nowMs) {
        throw UnavailableGmItemApprovalStore.unavailable();
    }
}
