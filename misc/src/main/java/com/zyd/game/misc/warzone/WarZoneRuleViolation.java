package com.zyd.game.misc.warzone;

import java.util.Objects;

/**
 * 一条校验失败：失败码 + <b>可定位的细节</b>。
 *
 * <p><b>为什么细节用字符串而不是结构化字段</b>：不同失败码需要的定位信息不同
 * （{@code UNKNOWN_ZONE} 要 zoneId，{@code MERGE_UNIT_SPLIT} 要 resourceId 与两个组号）。
 * 强行统一成一个结构会得到一堆「有时候是 null」的字段，读的人反而更慢。
 * 代价是调用方不能靠字段做机器判断 —— 那种判断应当用 {@link #code()}。
 *
 * @param code   失败码
 * @param detail 细节（必须包含 zone/组/resourceId 中至少一个可定位信息）
 */
public record WarZoneRuleViolation(ValidationCode code, String detail) {

    public WarZoneRuleViolation {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(detail, "detail");
        if (detail.isBlank()) {
            throw new IllegalArgumentException("校验细节不能为空：code=" + code);
        }
    }

    @Override
    public String toString() {
        return code + ": " + detail;
    }
}