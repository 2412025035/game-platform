package com.zyd.game.crossserver.match;

import java.util.LinkedHashMap;
import java.util.Map;

import com.zyd.game.crossserver.CrossFeatureModule;
import com.zyd.game.crossserver.FeatureLifecycleType;
import com.zyd.game.crossserver.WarZoneUnit;
import com.zyd.game.crossserver.WarZoneUnitContext;
import com.zyd.game.misc.match.MatchQueueStore;
import com.zyd.game.rpc.crossserver.CrossServerHandler;
import com.zyd.game.rpc.match.MatchCalls;

/**
 * <b>跨服匹配玩法（{@code purpose="ddz-match"}）</b>：接收游戏服的入队 / 取消意图并裁决凑桌。
 *
 * <p><b>无状态</b>：队列在 Redis ZSET（多游戏服共享），凑桌规则是纯计算的
 * {@code misc.match.Matchmaker}。单元不持有队列也不持有房间实例，进程随时可重启，凑桌进度不丢。
 *
 * <p><b>为什么放在 crossserver 而不是 mainserver</b>：匹配必须看到<b>所有</b>游戏服的队列，
 * 单机内存队列永远凑不齐不同区服的玩家。跨服进程是唯一天然汇聚点，且它已经有无状态单元
 * 的装载 / 卸载生命周期。
 *
 * <p><b>队列存储从哪来</b>：由部署装配注入（与 crossserver 连控制面同一性质）。
 * 为 {@code null} 时入队被拒（{@code MATCH_STORE_UNAVAILABLE}），不静默丢意图。
 *
 * <p><b>操作处理器怎么拿到单元</b>：宿主把每个操作包成「先路由、再投递到该组 Actor」，
 * 处理器从 {@code call.route().attachment()} 取到本次请求落到的 {@link DdzMatchUnit}。
 * 一个 purpose 的每个组各有自己的单元，所以不能把单元做成模块字段。
 *
 * <p><b>操作名从契约推导</b>（{@link MatchCalls#OPERATION_JOIN}），不手写字符串：拼错了仍然
 * 编译通过，而对端回 {@code UNSUPPORTED}。
 */
public final class DdzMatchModule implements CrossFeatureModule {

    /** 用途名（配置里的 {@code purposes} 必须包含它）。 */
    public static final String PURPOSE = MatchCalls.PURPOSE;

    /** 斗地主默认房型（客户端不传时用）。 */
    public static final String DEFAULT_ROOM_TYPE = "doudizhu";

    /** 斗地主一桌人数（P1 固定 3 人；四人场由房型携带，后续扩）。 */
    public static final int SEATS = 3;

    private final MatchQueueStore store;

    /** @param store 跨服共享的匹配队列；{@code null} = 本部署没接 Redis（入队会被拒） */
    public DdzMatchModule(MatchQueueStore store) {
        this.store = store;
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
        // 队列在 Redis、规则是纯计算：单元本身没有需要装载 / 刷库的内存态。
        return new DdzMatchUnit(store, SEATS);
    }

    private static DdzMatchUnit unitOf(CrossServerHandler.Call call) {
        Object attachment = call.route().attachment();
        if (attachment instanceof DdzMatchUnit unit) {
            return unit;
        }
        throw new IllegalStateException("ddz-match 的路由附件不是 DdzMatchUnit："
                + (attachment == null ? "null" : attachment.getClass().getName()));
    }
}
