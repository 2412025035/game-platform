package com.zyd.game.misc.warzone;

import java.util.Objects;

/**
 * 战区身份：<b>用途 + 周期 + 组号</b>。
 *
 * <p><b>为什么版本号不在这里</b>：版本属于「发布记录」，不是战区的身份。
 * 把版本写入身份会让「同一战区在下一版本里还是它自己」这件事表达不出来 ——
 * 而活动跨版本保持原成员正是要验证的性质（任务书 §8.3）。
 *
 * @param purpose    用途标识（配置数据，例如 {@code ranking}；<b>不是枚举</b>）
 * @param periodKey  周期标识（例如 {@code 2026-11-03}；同样由配置/调用方决定格式）
 * @param groupIndex 组号，从 0 开始
 */
public record WarZoneRef(String purpose, String periodKey, int groupIndex) {

    public WarZoneRef {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(periodKey, "periodKey");
        if (purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        if (groupIndex < 0) {
            throw new IllegalArgumentException("groupIndex 不能为负：" + groupIndex);
        }
    }
}