package com.zyd.game.crossserver.match;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import com.zyd.game.crossserver.CrossActorDispatcher;
import com.zyd.game.crossserver.CrossFeatureModule;
import com.zyd.game.crossserver.FeatureLifecycleType;
import com.zyd.game.crossserver.WarZoneUnit;
import com.zyd.game.crossserver.WarZoneUnitContext;
import com.zyd.game.rpc.crossserver.CrossServerHandler;
import com.zyd.game.rpc.match.RoomCalls;

/**
 * <b>跨服房间玩法（{@code purpose="ddz-room"}）</b>：在跨服分片里承载斗地主房间。
 *
 * <p><b>为什么与 {@code ddz-match} 分开成两个 purpose</b>：匹配是无状态裁决（可随时重启、
 * 进度不丢），房间是有状态的（座位、手牌、计时器只在分片 actor 里）。生命周期与故障语义不同，
 * 合成一个 purpose 会让「匹配功能升级」被迫重启所有对局。两者共用同一个路由组，
 * 凑桌后的进房不会跨组。
 *
 * <p><b>用途名</b>：{@link RoomCalls#PURPOSE} 与匹配契约同源，游戏服侧不需要记两个字符串。
 */
public final class DdzRoomModule implements CrossFeatureModule {

    /** 用途名（配置里的 {@code purposes} 必须包含它）。 */
    public static final String PURPOSE = RoomCalls.PURPOSE;

    private final WarZoneUnitContext context;

    /**
     * @param context 本组上下文（含回源网关与代次）
     */
    public DdzRoomModule(WarZoneUnitContext context) {
        this.context = context;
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
        operations.put(RoomCalls.OPERATION_ENTER, call -> unitOf(call).handle(call.operation(), call.payload()));
        return operations;
    }

    @Override
    public WarZoneUnit createUnit(WarZoneUnitContext unitContext) {
        // 单元的 Actor 入口按本 purpose 懒取：宿主为每个 purpose 建一个 CrossActorDispatcher。
        return new DdzRoomUnit(new CrossActorDispatcher(PURPOSE), context.gateway(),
                new Random(new SecureRandom().nextLong()));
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
