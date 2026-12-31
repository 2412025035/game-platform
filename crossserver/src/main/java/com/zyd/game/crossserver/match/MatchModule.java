package com.zyd.game.crossserver.match;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.crossserver.CrossFeatureModule;
import com.zyd.game.crossserver.CrossMetricsRuntime;
import com.zyd.game.crossserver.CrossServerMetrics;
import com.zyd.game.crossserver.FeatureLifecycleType;
import com.zyd.game.crossserver.WarZoneUnit;
import com.zyd.game.crossserver.WarZoneUnitContext;
import com.zyd.game.misc.match.MatchQueueRedis;
import com.zyd.game.misc.match.MatchQueueStore;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.plugin.GamePlugin;
import com.zyd.game.misc.room.plugin.GamePlugins;
import com.zyd.game.rpc.crossserver.CrossServerHandler;
import com.zyd.game.rpc.match.MatchCalls;

/**
 * <b>跨服匹配玩法（{@code purpose="match"}）</b>：接收游戏服的入队 / 取消意图并裁决凑桌。
 *
 * <p><b>无状态</b>：队列在 Redis ZSET（多游戏服共享），凑桌规则是纯计算的
 * {@code misc.match.Matchmaker}。单元不持有队列也不持有房间实例，进程随时可重启，凑桌进度不丢。
 *
 * <p><b>为什么放在 crossserver 而不是 mainserver</b>：匹配必须看到<b>所有</b>游戏服的队列，
 * 单机内存队列永远凑不齐不同区服的玩家。跨服进程是唯一天然汇聚点，且它已经有无状态单元
 * 的装载 / 卸载生命周期。
 *
 * <p><b>队列存储从哪来</b>：{@link java.util.ServiceLoader} 用无参构造实例化本模块，无参构造按
 * {@link MatchQueueRedis} 的键（{@code matchQueue.redis.host/port/db}，宿主启动前从配置导出到系统属性）
 * 建 Redis 连接池。生产配置里启用 {@code match} 却缺 Redis 键时，{@code CrossServerHostConfig}
 * 解析阶段就会失败（不静默）；单测 / 未配 Redis 的环境里 store 为 {@code null}，入队回
 * {@code MATCH_STORE_UNAVAILABLE}。
 *
 * <p><b>按组隔离</b>：每个单元把自己的 {@code groupIndex} 作为队列作用域（{@code g<groupIndex>}）
 * 传给 {@link MatchUnit}，不同组的排队者互不占用快照窗口。
 *
 * <p><b>操作处理器怎么拿到单元</b>：宿主把每个操作包成「先路由、再投递到该组 Actor」，
 * 处理器从 {@code call.route().attachment()} 取到本次请求落到的 {@link MatchUnit}。
 * 一个 purpose 的每个组各有自己的单元，所以不能把单元做成模块字段。
 *
 * <p><b>操作名从契约推导</b>（{@link MatchCalls#OPERATION_JOIN}），不手写字符串：拼错了仍然
 * 编译通过，而对端回 {@code UNSUPPORTED}。
 */
public final class MatchModule implements CrossFeatureModule {

    /** 用途名（配置里的 {@code purposes} 必须包含它）。 */
    public static final String PURPOSE = MatchCalls.PURPOSE;

    private final MatchQueueStore store;

    private final CrossServerMetrics metrics;

    /**
     * 生产装配（{@code ServiceLoader} 用）：按 {@link MatchQueueRedis} 的系统属性建 Redis 队列。
     * 缺配置时 store 为 {@code null}（配置校验已把这种部署挡在启动期，见类注释）。
     */
    public MatchModule() {
        this(MatchQueueRedis.openIfConfigured());
    }

    /** @param store 跨服共享的匹配队列；{@code null} = 本部署没接 Redis（入队会被拒） */
    public MatchModule(MatchQueueStore store) {
        this(store, CrossMetricsRuntime.currentOrNull());
    }

    /** 用例 / 组合根注入指标（{@code null} = 若进程已安装全局指标则用之，否则不记）。 */
    public MatchModule(MatchQueueStore store, CrossServerMetrics metrics) {
        this.store = store;
        this.metrics = metrics;
    }

    @Override
    public String purpose() {
        return PURPOSE;
    }

    @Override
    public FeatureLifecycleType lifecycleType() {
        // 常驻功能：匹配是所有游戏服都要用的基础能力，不是某一期活动。
        return FeatureLifecycleType.PERSISTENT;
    }

    @Override
    public Map<String, CrossServerHandler> operations() {
        Map<String, CrossServerHandler> operations = new LinkedHashMap<>();
        operations.put(MatchCalls.OPERATION_JOIN, call -> unitOf(call).handle(call.operation(), call.payload()));
        operations.put(MatchCalls.OPERATION_CANCEL, call -> unitOf(call).handle(call.operation(), call.payload()));
        return operations;
    }

    @Override
    public WarZoneUnit createUnit(WarZoneUnitContext context) {
        CrossServerMetrics effective = metrics == null ? CrossMetricsRuntime.currentOrNull() : metrics;
        if (effective != null) {
            effective.unitLoaded(PURPOSE);
        }
        // 队列在 Redis、规则是纯计算：单元本身没有需要装载 / 刷库的内存态。
        // 把本组区服、组作用域与回源网关交给单元：凑齐后只在本组成员里成桌，并经通道 C 推 match.found。
        return new MatchUnit(store, roomTypes(), context.zoneIds(), context.gateway(),
                "g" + context.groupIndex(), effective, System::currentTimeMillis);
    }

    private static Map<String, RoomType> roomTypes() {
        Map<String, RoomType> result = new LinkedHashMap<>();
        for (GamePlugin plugin : GamePlugins.load()) {
            for (RoomType type : plugin.roomTypes()) {
                if (result.putIfAbsent(type.typeId(), type) != null) {
                    throw new IllegalStateException("重复的房型配置：" + type.typeId());
                }
            }
        }
        return Map.copyOf(result);
    }

    private static MatchUnit unitOf(CrossServerHandler.Call call) {
        Object attachment = call.route().attachment();
        if (attachment instanceof MatchUnit unit) {
            return unit;
        }
        throw new IllegalStateException("match 的路由附件不是 MatchUnit："
                + (attachment == null ? "null" : attachment.getClass().getName()));
    }
}
