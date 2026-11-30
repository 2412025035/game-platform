package com.zyd.game.misc.mail;

import java.util.Objects;

/**
 * 邮件里的一项附件（{@code type:defineId:amount}）。
 *
 * <p><b>为什么字段与 {@code GmItemCommand.Row} 相同</b>：两处表达的都是「发什么」，
 * 而领取时的实际发放走同一条路径（{@code UserItemService.grant}）。字段一致让
 * 「邮件附件 → 发放请求」是一次直接映射，不需要中间转换表。
 *
 * <p><b>校验放在构造期</b>：种类名会进线格式与 SQL，defineId/amount 会进算术，
 * 非法值越晚发现越贵（例如 amount 为负会变成扣减）。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param type     物品种类（{@code currency} / {@code prop} …，与 {@code ItemType.storageName} 一致）
 * @param defineId 定义 id（&gt; 0）
 * @param amount   数量（&gt; 0；扣减走另一条命令，不在这里表达）
 */
public record MailAttachment(String type, int defineId, long amount) {

    public MailAttachment {
        Objects.requireNonNull(type, "type 不能为 null");
        if (!type.matches("[a-z][a-z0-9_]*")) {
            throw new IllegalArgumentException("附件种类形态非法（需要 [a-z][a-z0-9_]*，"
                    + "与 ItemType.storageName 一致）：" + type);
        }
        if (defineId <= 0) {
            throw new IllegalArgumentException("defineId 必须为正：" + defineId);
        }
        if (amount <= 0) {
            throw new IllegalArgumentException("附件数量必须为正（扣减走另一条命令）：" + amount);
        }
    }
}
