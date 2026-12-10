package com.zyd.game.gameserver.admin;

import java.util.HashMap;
import java.util.Map;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.zone.ZoneUnit;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.gameserver.zone.placement.PlacementRuntime;

/**
 * {@code placement_info}：打印合服单元的归属、代次、状态、租约剩余与路由计数（P0 只读）。
 *
 * <p><b>为什么现在就要这条命令</b>：P0 不改行为，唯一能证明「归属视图真的接上了」的就是
 * 运维能看到它。没有这条出口时，{@code PlacementRuntime} 只能靠日志猜，而日志会被其它模块淹掉。
 *
 * <p><b>为什么在线数只对「本机单元」有值</b>：在线用户表在持有单元的进程里；别的进程只能回答
 * 「我不知道」，所以显示 {@code n/a}。把 {@code n/a} 写成 0 会让运维以为「那个单元没人」。
 *
 * <p><b>为什么读 {@link PlacementRuntime#current()} 而不是构造期注入</b>：管理命令在
 * {@code AdminCommandDispatcher} 里静态建表，拿不到运行时扩展对象；与
 * {@code UserCallRuntime} / {@code WarZoneRuntime} 同一套做法。
 *
 * <p><b>并发</b>：管理命令在会话 lane 上执行，多个管理会话可以并行；本类无状态。
 */
class AdminHandler_PlacementInfo extends AdminHandler {

    static final String COMMAND = "placement_info";

    AdminHandler_PlacementInfo(String description) {
        super(description);
    }

    @Override
    public void handleEvent(AdminRequestEvent event) {
        PlacementRuntime runtime = PlacementRuntime.current().orElse(null);
        String text;
        if (runtime == null) {
            text = "placement:n/a (PlacementRuntime 未安装：启动链没有调用 startPlacement)\n";
        } else {
            Map<Integer, Integer> onlineUsersByUnit = new HashMap<>();
            for (ZoneUnit unit : ZoneService.instance.getZoneUnitListSilently()) {
                onlineUsersByUnit.put(Integer.valueOf(unit.getZoneUnitId()),
                        Integer.valueOf(unit.getOnlineUsers().size()));
            }
            text = runtime.describe(onlineUsersByUnit::get);
            // 归属域索引：切主/closeScope 的覆盖面要能被运维看到，否则「为什么这个单元的 actor 没关」
            // 只能靠日志猜。只读摘要（scope 数、actor 数、top 5）。
            text = text + "scope: " + com.zyd.game.actor.ActorRuntimeMonitor.scopeSummary() + "\n";
        }
        sendAdminResponse(AdminResultCode.SUCCESS, "\n" + text, event.session);
    }
}
