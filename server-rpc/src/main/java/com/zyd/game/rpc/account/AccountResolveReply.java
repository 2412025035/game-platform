package com.zyd.game.rpc.account;

/**
 * 账号解析应答。
 *
 * @param accountId 账号 id（同一 platform + thirdAccount 永远得到同一个值）
 * @param created   本次是否新建账号主体（不是「渠道映射竞争失败后回读」）
 * @param hadAuth   是否已存在有效实名信息
 * @param adult     按当前日期与身份证计算是否成年；未实名时为 false
 */
public record AccountResolveReply(long accountId, boolean created, boolean hadAuth, boolean adult) {

    public AccountResolveReply {
        if (accountId <= 0) {
            throw new IllegalArgumentException("accountId 必须为正：" + accountId);
        }
        if (!hadAuth && adult) {
            throw new IllegalArgumentException("未实名账号不能是成年状态");
        }
    }
}
