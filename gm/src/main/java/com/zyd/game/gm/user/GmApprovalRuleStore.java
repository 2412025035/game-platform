package com.zyd.game.gm.user;

import java.util.List;

/**
 * <b>审批阈值规则的唯一运行期来源</b>（{@code platform_gm.gm_approval_rule}）。
 *
 * <p>读取失败必须抛异常（caller 转成 fail-closed 的 503），<b>不能</b>返回空列表：
 * 空列表配合默认值可能变成「全部免审批」。
 *
 * <p><b>并发</b>：实现必须线程安全；读取不加锁，也不缓存跨请求的可变状态
 * （规则量小，每次受理读一次即可，避免「改了规则不生效」的困惑）。
 */
public interface GmApprovalRuleStore {

    /**
     * 读全部规则（含停用）。
     *
     * @return 规则列表；表为空时返回空列表
     */
    List<GmApprovalRule> findAll();

    /**
     * 整体替换规则（导入 / 管理端维护的唯一写入口）。
     *
     * <p>先删后插在同一个事务里完成：部分导入会让规则表停在「一半新一半旧」的状态，
     * 而审批判定恰好读的就是它。
     *
     * @param rules     新规则集（可为空 = 清空）
     * @param updatedBy 操作员（写进每行的 {@code UpdatedBy}）
     * @param nowMs     当前时刻
     * @return 写入后的规则（带库分配的自增 id）
     */
    List<GmApprovalRule> replaceAll(List<GmApprovalRule.Draft> rules, String updatedBy, long nowMs);
}
