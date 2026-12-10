package com.zyd.game.gameserver.zone.config;

import java.io.Serializable;
import java.util.Date;
import java.util.List;
import java.util.Objects;

/**
 * <b>一条合服记录</b>：谁（{@code taskIdentifier}）在什么时候，把哪些合服单元并进了哪个单元。
 *
 * <p><b>它回答的问题</b>：{@code Zone#isZoneMerge()} 要判断"我这个单元是不是被合进来的"，
 * 用的是 {@link #toZoneRId}；统计与活动还要知道"并之前是哪些服"（{@link #fromZoneIdList}）。
 * 这些字段一旦读错，表现是"合过服的区服在活动里被当成没合过"，不报错。
 *
 * <p><b>为什么 {@code enableActivity} 是布尔而不是数字</b>：库里是 {@code tinyint}，
 * 外部的实现用 {@code rs.getInt(...) != 0}（<b>不是</b> {@code Boolean.parseBoolean}）——
 * 后者会把 {@code "1"} 读成 {@code false}（与 2026-11-12 配置缓存那次同一个坑）。
 * 本类只承载已解析好的布尔值，解析在加载器里做。
 *
 * <p><b>不可变</b>：字段 {@code final}；两个列表按 {@code List.copyOf} 复制成不可变视图
 * （合服记录来自配置表、被多个线程读，可变集合会让"配置在运行期漂移"且没有日志）。
 *
 * <p><b>并发</b>：不可变，可被任意线程共享。
 */
public final class ZoneMergeRecord implements Serializable {

    private static final long serialVersionUID = -7576634285414682282L;

    public final String taskIdentifier;

    public final Date recordDateTime;

    public final List<Integer> fromZoneRIdList;

    public final int toZoneRId;

    public final List<Integer> toZoneIdList;

    public final List<Integer> fromZoneIdList;

    public final boolean enableActivity;

    public ZoneMergeRecord(String taskIdentifier, Date recordDateTime,
                           List<Integer> fromZoneRIdList, int toZoneRId,
                           List<Integer> toZoneIdList, List<Integer> fromZoneIdList,
                           boolean enableActivity) {
        this.taskIdentifier = taskIdentifier;
        this.recordDateTime = recordDateTime == null ? null : new Date(recordDateTime.getTime());
        this.fromZoneRIdList = List.copyOf(fromZoneRIdList == null ? List.<Integer>of() : fromZoneRIdList);
        this.toZoneRId = toZoneRId;
        this.toZoneIdList = List.copyOf(toZoneIdList == null ? List.<Integer>of() : toZoneIdList);
        this.fromZoneIdList = List.copyOf(fromZoneIdList == null ? List.<Integer>of() : fromZoneIdList);
        this.enableActivity = enableActivity;
    }

    /** 该合服记录是否把 {@code zoneResourceId} 作为"目标单元"。 */
    public boolean mergedInto(int zoneResourceId) {
        return toZoneRId == zoneResourceId;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ZoneMergeRecord)) {
            return false;
        }
        ZoneMergeRecord that = (ZoneMergeRecord) other;
        return enableActivity == that.enableActivity
                && toZoneRId == that.toZoneRId
                && Objects.equals(taskIdentifier, that.taskIdentifier)
                && Objects.equals(recordDateTime, that.recordDateTime)
                && fromZoneRIdList.equals(that.fromZoneRIdList)
                && toZoneIdList.equals(that.toZoneIdList)
                && fromZoneIdList.equals(that.fromZoneIdList);
    }

    @Override
    public int hashCode() {
        return Objects.hash(taskIdentifier, recordDateTime, fromZoneRIdList, toZoneRId,
                toZoneIdList, fromZoneIdList, enableActivity);
    }

    @Override
    public String toString() {
        return "ZoneMergeRecord[task=" + taskIdentifier + ", toZoneRId=" + toZoneRId
                + ", fromZoneRIdList=" + fromZoneRIdList
                + ", toZoneIdList=" + toZoneIdList + ", fromZoneIdList=" + fromZoneIdList
                + ", enableActivity=" + enableActivity + ']';
    }
}
