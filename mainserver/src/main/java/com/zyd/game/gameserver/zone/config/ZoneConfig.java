package com.zyd.game.gameserver.zone.config;

import com.zyd.game.base.util.Dates;

import java.io.Serializable;
import java.util.Collections;
import java.util.Date;
import java.util.Objects;
import java.util.Set;

/**
 * <b>一个区服的配置快照</b>（资源库 {@code ZoneConfig} 一行）。
 *
 * <p><b>定位</b>：它是"配置"，不是"运行期区服对象"。运行期对象（{@code Zone}）持有在线用户、
 * 服级变量等；本类只承载从库里读出来的、只读的那部分，热更时整体替换。
 *
 * <p><b>几条必须照抄的口径（改了就静默算错）</b>：
 * <ul>
 *   <li><b>{@link #getOpenDays(long)} 的跨天基准是"当天 08:00"</b>：08:00 之前算前一天。
 *       所以"开服第 1 天"是开服当天 08:00 之后到次日 08:00 之前；把基准改成 00:00 会让所有
 *       按"开服天数"的活动提前一天；</li>
 *   <li><b>{@link #isAtRunTime()} / {@link #isDisplayTime()} 用配置里的 {@code NowDateTime}</b>
 *       （SQL 的 {@code NOW()}），<b>不是</b>本机时钟：多台机器时钟不一致时，用本机时钟会让
 *       "同一时刻不同进程对'是否在运行期'给出不同答案"；</li>
 *   <li><b>{@link #getUserDbAlias()} 是可选覆写</b>：{@code null} / 空白表示"按默认命名
 *       {@code user_z<zoneId>} 推导"，只有部署方明确要把某个区号的玩家库并到别处（例如本地单库
 *       开发把所有区都指到 {@code user_0_0}）时才填。填错的表现是"玩家落到不存在的库"，
 *       所以它参与 {@link #isStructurallyConsistent(ZoneConfig)} —— 改它必须重建运行期对象。</li>
 * </ul>
 *
 * <p><b>并发</b>：除 {@code resourceConfig} 这个反向链接外全部 {@code final}；
 * 那个链接用 {@code volatile} + setter，因为合服单元配置是先建单元再回填区服
 * （构造顺序由加载器决定，见下一批的加载器）。读到的单元配置要么是旧的、要么是新的，不会"半新半旧"。
 */
public final class ZoneConfig implements Serializable {

    private static final long serialVersionUID = -5119235760403445889L;

    private final int zoneId;

    private final String zoneName;

    private final int zoneDisplayId;

    private final int zoneResourceId;

    private final Date openDateTime;

    private final boolean using;

    private final boolean enableLimitRegister;

    private final int curRegisterCount;

    private final int maxRegisterCount;

    private final int maxOnlineCount;

    private final Date displayStartDateTime;

    private final Date displayEndDateTime;

    private final Date runStartDateTime;

    private final Date runEndDateTime;

    private final String stateExpression;

    private final String markExpression;

    /** 读配置那一刻的库时间（SQL {@code NOW()}）。 */
    private final Date nowDateTime;

    private final Set<String> tags;

    private final int batchId;

    /** 显式覆写的玩家库别名；{@code null} 表示按 {@code user_z<zoneId>} 推导。 */
    private final String userDbAlias;

    private volatile ZoneResourceConfig resourceConfig;

    public ZoneConfig(int zoneId, String zoneName, int zoneDisplayId, int zoneResourceId,
                      Date openDateTime, boolean using, boolean enableLimitRegister,
                      int curRegisterCount, int maxRegisterCount, int maxOnlineCount,
                      Date displayStartDateTime, Date displayEndDateTime,
                      Date runStartDateTime, Date runEndDateTime,
                      String stateExpression, String markExpression,
                      Date nowDateTime, Set<String> tags, int batchId) {
        this(zoneId, zoneName, zoneDisplayId, zoneResourceId, openDateTime, using, enableLimitRegister,
                curRegisterCount, maxRegisterCount, maxOnlineCount,
                displayStartDateTime, displayEndDateTime, runStartDateTime, runEndDateTime,
                stateExpression, markExpression, nowDateTime, tags, batchId, null);
    }

    /**
     * @param userDbAlias 显式覆写的玩家库别名（资源库 {@code ZoneConfig.UserDbAlias}）。
     *                    {@code null} / 空白视为"没覆写"，由 {@code UserDbRouteTable} 按
     *                    {@code user_z<originZoneId>} 推导。
     */
    public ZoneConfig(int zoneId, String zoneName, int zoneDisplayId, int zoneResourceId,
                      Date openDateTime, boolean using, boolean enableLimitRegister,
                      int curRegisterCount, int maxRegisterCount, int maxOnlineCount,
                      Date displayStartDateTime, Date displayEndDateTime,
                      Date runStartDateTime, Date runEndDateTime,
                      String stateExpression, String markExpression,
                      Date nowDateTime, Set<String> tags, int batchId, String userDbAlias) {
        this.zoneId = zoneId;
        this.zoneName = zoneName;
        this.zoneDisplayId = zoneDisplayId;
        this.zoneResourceId = zoneResourceId;
        this.openDateTime = openDateTime;
        this.using = using;
        this.enableLimitRegister = enableLimitRegister;
        this.curRegisterCount = curRegisterCount;
        this.maxRegisterCount = maxRegisterCount;
        this.maxOnlineCount = maxOnlineCount;
        this.displayStartDateTime = displayStartDateTime;
        this.displayEndDateTime = displayEndDateTime;
        this.runStartDateTime = runStartDateTime;
        this.runEndDateTime = runEndDateTime;
        this.stateExpression = stateExpression;
        this.markExpression = markExpression;
        this.nowDateTime = nowDateTime;
        this.tags = tags == null ? Collections.<String>emptySet() : tags;
        this.batchId = batchId;
        this.userDbAlias = userDbAlias == null || userDbAlias.trim().isEmpty() ? null : userDbAlias.trim();
    }

    /** 回填合服单元配置（加载器在单元配置建好之后调用；只在快照装配期发生）。 */
    public void setResourceConfig(ZoneResourceConfig resourceConfig) {
        this.resourceConfig = Objects.requireNonNull(resourceConfig, "resourceConfig");
    }

    public boolean isUsing() {
        return using;
    }

    /** 是否处于运行期：启用 + 库时间落在 {@code [RunStartDateTime, RunEndDateTime]} 内。 */
    public boolean isAtRunTime() {
        return using && nowDateTime.after(runStartDateTime) && nowDateTime.before(runEndDateTime);
    }

    /** 是否处于展示期：启用 + 库时间落在 {@code [DisplayStartDateTime, DisplayEndDateTime]} 内。 */
    public boolean isDisplayTime() {
        return using && nowDateTime.after(displayStartDateTime) && nowDateTime.before(displayEndDateTime);
    }

    public String getStateExpression() {
        return stateExpression;
    }

    public String getMarkExpression() {
        return markExpression;
    }

    public int getZoneId() {
        return zoneId;
    }

    public String getName() {
        return zoneName;
    }

    /** 对外展示的区服编号；库里没配（0）时回落到 {@code zoneId}。 */
    public int getZoneDisplayId() {
        return zoneDisplayId == 0 ? zoneId : zoneDisplayId;
    }

    /** 对外展示的区服编号；库里没配（0）时用调用方给的默认值。 */
    public int getZoneDisplayId(int defaultValue) {
        return zoneDisplayId <= 0 ? defaultValue : zoneDisplayId;
    }

    public boolean enableLimitRegister() {
        return enableLimitRegister;
    }

    /** 开服时间，精确到时分秒。 */
    public Date getOpenDateTime() {
        return openDateTime == null ? null : new Date(openDateTime.getTime());
    }

    /** 开服日期，精确到天。 */
    public Date getOpenDate() {
        return openDateTime == null ? null : Dates.toDate(openDateTime.getTime());
    }

    /**
     * 开服天数：以"当天 08:00"为跨天基准，开服当天算第 1 天；未到开服时间返回 0。
     *
     * <p>刷新时间基准来自 {@link com.zyd.game.gameserver.constant.TimeScope#SERVER_DAILY_REFRESH}
     * （当前每天 08:00），换算逻辑抽在 {@link ZoneOpenDays} 一处 —— 已被合掉的老区用的是同一口径。
     */
    public int getOpenDays(long timeMs) {
        return ZoneOpenDays.between(openDateTime, timeMs);
    }

    /** 开服天数（按本机当前时间）；未到开服时间返回 0。 */
    public int getOpenDays() {
        return getOpenDays(System.currentTimeMillis());
    }

    public int getCurRegisterCount() {
        return curRegisterCount;
    }

    public int getMaxRegisterCount() {
        return maxRegisterCount;
    }

    public int getMaxOnlineCount() {
        return maxOnlineCount;
    }

    public int getZoneResourceId() {
        return zoneResourceId;
    }

    public ZoneResourceConfig getResourceConfig() {
        return resourceConfig;
    }

    public Set<String> getTags() {
        return Collections.unmodifiableSet(tags);
    }

    public int getBatchId() {
        return batchId;
    }

    /**
     * 显式覆写的玩家库别名（资源库 {@code ZoneConfig.UserDbAlias}）；没覆写时返回 {@code null}。
     *
     * <p><b>为什么是 null 而不是默认值</b>：默认值 {@code user_z<zoneId>} 由
     * {@code UserDbRouteTable} 一处生成 —— 若这里也生成一遍，就有了两套默认命名，
     * 将来改约定必然漏改一处，表现是"单人路由与全库扫描对不上"。
     */
    public String getUserDbAlias() {
        return userDbAlias;
    }

    /**
     * 与另一份配置是否<b>结构一致</b>（热更时决定要不要<b>重建</b>运行期对象）。
     *
     * <p><b>只比"决定数据归属与可用性"的字段</b>：{@code zoneId}、{@code zoneResourceId}、
     * {@code isAtRunTime()}、{@code userDbAlias}，以及单元的结构字段（见
     * {@link ZoneResourceConfig#isStructurallyConsistent}）。
     * 这些变了，运行期对象必须销毁重建 —— 否则会串库（用错库）或让"已停的服"继续接人。
     *
     * <p><b>其余字段都是热可变字段</b>：区名、展示编号、开服时间、在线上限、注册上限、
     * 是否限制注册、当前注册数、展示窗口、状态/标记表达式、标签、批次。
     * 它们只影响"读到的值"，不改变"这个对象该不该存在"，所以热更只替换配置引用、<b>零踢人</b>
     * （{@code ZoneRuntimeCoordinator#swapConfigs}）。
     *
     * <p><b>为什么不比"本机归属"</b>：归属由 {@code LocalZoneMatcher} 在加载时按
     * {@code ZoneResource.NodeId} 过滤。某服不再属于本机时它根本不会出现在本轮配置里，
     * 走的是"已启动但配置里没有"的销毁路径 —— 多比一次反而会在"同一进程接管更多节点"时白踢一次人。
     *
     * <p><b>不比 {@code nowDateTime}</b>：每次读都不一样，比了等于永远不一致。
     */
    public boolean isStructurallyConsistent(ZoneConfig other) {
        if (this == other) {
            return true;
        }
        if (other == null) {
            return false;
        }
        if (zoneId != other.zoneId
                || zoneResourceId != other.zoneResourceId
                || isAtRunTime() != other.isAtRunTime()
                || !Objects.equals(userDbAlias, other.userDbAlias)) {
            return false;
        }
        ZoneResourceConfig mine = resourceConfig;
        ZoneResourceConfig theirs = other.resourceConfig;
        if (mine == null || theirs == null) {
            return mine == theirs;
        }
        return mine.isStructurallyConsistent(theirs);
    }

    @Override
    public String toString() {
        return "ZoneConfig[zoneId=" + zoneId + ", name=" + zoneName
                + ", zoneResourceId=" + zoneResourceId
                + ", openDateTime=" + openDateTime + ']';
    }
}
