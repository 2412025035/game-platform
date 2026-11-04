package com.zyd.game.misc.warzone;

import java.util.Objects;

/**
 * 预览里「这个服为什么没进任何战区」。
 *
 * <p><b>为什么排除必须显式列出</b>：战区少一个服，现象是「活动里少了一个服」，
 * 而那时已经很难回溯到「当初为什么没算进去」。把原因留在预览里，等于把排查成本前置。
 *
 * @param zoneId 被排除的区服
 * @param reason 原因（人可读，要能让运维直接判断该不该调整规则/配置）
 */
public record Exclusion(int zoneId, String reason) {

    public Exclusion {
        Objects.requireNonNull(reason, "reason");
    }
}