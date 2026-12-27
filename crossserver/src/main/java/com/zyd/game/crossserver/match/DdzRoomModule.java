package com.zyd.game.crossserver.match;

import com.zyd.game.crossserver.CrossActorDispatcher;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import com.zyd.game.crossserver.CrossFeatureModule;
import com.zyd.game.crossserver.CrossMetricsRuntime;
import com.zyd.game.crossserver.CrossServerMetrics;
import com.zyd.game.crossserver.FeatureLifecycleType;
import com.zyd.game.crossserver.WarZoneUnit;
import com.zyd.game.crossserver.WarZoneUnitContext;
import com.zyd.game.rpc.crossserver.CrossServerHandler;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.ticket.RoomTicketRedis;
import com.zyd.game.rpc.ticket.RoomTicketStore;
import com.zyd.game.rpc.warzone.publish.Slf4jLogSink;

/**
 * <b>跨服房间玩法（{@code purpose="ddz-room"}）</b>：在跨服分片里承载斗地主房间。
 *
 * <p><b>为什么与 {@code ddz-match} 分开成两个 purpose</b>：匹配是无状态裁决（可随时重启、
 * 进度不丢），房间是有状态的（座位、手牌、计时器只在分片 actor 里）。生命周期与故障语义不同，
 * 合成一个 purpose 会让「匹配功能升级」被迫重启所有对局，且宿主的「一个模块一个 purpose」校验
 * 会因两个模块声明同名 purpose 而直接拒绝启动。
 *
 * <p><b>用途名</b>：{@link RoomCalls#PURPOSE}（{@code "ddz-room"}），与匹配的 {@code "ddz-match"} 独立。
 *
 * <p><b>怎么被装上</b>：{@code ServiceLoader} 用无参构造实例化；单元的 Actor 入口、回源网关与
 * 租约代次全部来自宿主传入的 {@link WarZoneUnitContext}（模块本身不持有任何组状态）。
 *
 * <p><b>模块级共享件</b>：{@link RoomTicketStore}（票据消费，Redis 连接池）与
 * {@link CrossServerMetrics}（指标出口）由模块持有，所有单元共用同一份；
 * 不按单元建池 / 建注册表。票据 Redis 未配置时 store 为 {@code null}：路径 A 照常工作，
 * 带票请求明确回 {@code TICKET_UNAVAILABLE}。
 */
public final class DdzRoomModule implements CrossFeatureModule {

    /** 用途名（配置里的 {@code purposes} 必须包含它）。 */
    public static final String PURPOSE = RoomCalls.PURPOSE;

    private final RoomTicketStore ticketStore;

    private final CrossServerMetrics metrics;

    /** 生产装配（{@code ServiceLoader} 用）：无参；票据 Redis 读宿主从配置导出的系统属性。 */
    public DdzRoomModule() {
        this(RoomTicketRedis.openIfConfigured(), CrossMetricsRuntime.currentOrNull());
    }

    /** 注入票据存储（用例 / 自定义装配）；指标取进程当前安装的。 */
    public DdzRoomModule(RoomTicketStore ticketStore) {
        this(ticketStore, CrossMetricsRuntime.currentOrNull());
    }

    /** 全注入装配（用例可传记录型 / SimpleMeterRegistry 支撑的指标）。 */
    public DdzRoomModule(RoomTicketStore ticketStore, CrossServerMetrics metrics) {
        this.ticketStore = ticketStore;
        this.metrics = metrics;
    }

    @Override
    public String purpose() {
        return PURPOSE;
    }

    @Override
    public FeatureLifecycleType lifecycleType() {
        // 常驻：房间承载是所有对局的基础能力，不是某一期活动。
        return FeatureLifecycleType.PERSISTENT;
    }

    @Override
    public Map<String, CrossServerHandler> operations() {
        Map<String, CrossServerHandler> operations = new LinkedHashMap<>();
        operations.put(RoomCalls.OPERATION_CREATE, call -> unitOf(call).handle(call.operation(), call.payload()));
        operations.put(RoomCalls.OPERATION_ENTER, call -> unitOf(call).handle(call.operation(), call.payload()));
        operations.put(RoomCalls.OPERATION_ENTER_BY_TICKET,
                call -> unitOf(call).handle(call.operation(), call.payload()));
        for (String operation : new String[] {RoomCalls.OPERATION_LEAVE, RoomCalls.OPERATION_READY,
                RoomCalls.OPERATION_NEXT_ROUND, RoomCalls.OPERATION_GAME_COMMAND}) {
            operations.put(operation, call -> unitOf(call).handle(call.operation(), call.payload()));
        }
        return operations;
    }

    @Override
    public WarZoneUnit createUnit(WarZoneUnitContext unitContext) {
        CrossServerMetrics effective = metrics == null ? CrossMetricsRuntime.currentOrNull() : metrics;
        if (effective != null) {
            effective.unitLoaded(PURPOSE);
        }
        // 回源网关与 ownerEpoch 必须取宿主传给本组的上下文（不是模块构造时某一份）：
        // 单元随租约重建，切主后新单元拿到的是新代次。
        return new DdzRoomUnit(new CrossActorDispatcher(PURPOSE),
                unitContext.gateway(), new Random(new SecureRandom().nextLong()),
                new Slf4jLogSink(), unitContext.ownerEpoch(),
                ticketStore, effective);
    }

    private static DdzRoomUnit unitOf(CrossServerHandler.Call call) {
        Object attachment = call.route().attachment();
        if (attachment instanceof DdzRoomUnit unit) {
            return unit;
        }
        throw new IllegalStateException("ddz-room 的路由附件不是 DdzRoomUnit："
                + (attachment == null ? "null" : attachment.getClass().getName()));
    }
}
