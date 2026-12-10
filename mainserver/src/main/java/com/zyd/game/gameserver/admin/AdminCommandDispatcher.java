package com.zyd.game.gameserver.admin;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.log.MainLogger;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 管理命令表与分发：<b>两个引擎的入口共用这一份</b>。
 *
 * <p><b>为什么单独一个类</b>：外部 {@link AdminExtension} 与自有 {@link EngineAdminExtension}
 * 的差别只在「事件从哪来、怎么回包」，命令表（15 条）、异常兜底、未支持命令的应答都完全一样。
 * 各写一份的代价不是代码量，而是<b>两条路径的兜底会漂移</b> —— 例如一边记日志带 {@code cmdArgs}、
 * 另一边不带，排查时就会以为「这条命令没进来」。同一判据已用于 {@code UserResponses} /
 * {@code UserModuleLifecycle}。
 *
 * <p><b>为什么表是 {@code static} 且用 {@code LinkedHashMap}</b>：{@code print_admin} 直接打印它，
 * 顺序即展示顺序（按重要性排的），改成 {@code HashMap} 会让 GM 工具里的顺序随机变。
 *
 * <p><b>并发</b>：表只在 {@link #init()} 里填一次（引擎生命周期线程，早于任何会话），
 * 之后只读；{@link #dispatch} 在会话 lane 上执行，同一会话串行、不同会话并行 —— 处理器实例因此
 * 必须线程安全（它们只读配置/写引擎状态，见各自的类注释）。
 */
final class AdminCommandDispatcher {

    /** 命令 → 处理器。顺序即 {@code print_admin} 的展示顺序。 */
    static final Map<String, AdminHandler> HANDLERS = new LinkedHashMap<>(16, 0.75f, false);

    private AdminCommandDispatcher() {
    }

    /** 建表并初始化各处理器（幂等：重复调用只会重建同一张表）。 */
    static void init() {
        HANDLERS.clear();
        HANDLERS.putAll(buildTable());
        for (AdminHandler adminHandler : HANDLERS.values()) {
            try {
                adminHandler.init();
            } catch (Throwable t) {
                MainLogger.defaultLog.error("<AdminCommandDispatcher> init admin handler error. handler={}",
                        adminHandler.description, t);
            }
        }
    }

    /**
     * 只建表、<b>不调</b>各处理器的 {@code init()}。
     *
     * <p><b>为什么单独拆出来</b>：{@code init()} 会触发各处理器的启动副作用（外部单例初始化等），
     * 在用例里跑不动；而「某条命令到底注册没注册」是必须能被断言的事 —— 漏掉一行 {@code put} 的表现是
     * 「GM 敲命令回 UNSUPPORTED」，而代码看起来完全正常。用例只调这个方法。
     */
    static Map<String, AdminHandler> buildTable() {
        Map<String, AdminHandler> table = new LinkedHashMap<>(16, 0.75f, false);
        table.put("print_admin", new AdminHandler_PrintAdminCmds("打印所有管理员命令"));
        table.put("kick_out_user", new AdminHandler_KickOutUser("踢用户下线"));
        table.put("print_user", new AdminHandler_PrintUser("打印所有在线用户"));
        table.put("print_offlineUser", new AdminHandler_PrintOfflineUser("打印所有离线用户"));
        table.put("remove_offline_user", new AdminHandler_RemoveOfflineUser("移除离线的User对象"));
        table.put("cheat_user", new AdminHandler_CheatUser("封禁外挂玩家"));
        table.put("copyright", new AdminHandler_Copyright("版权声明"));
        table.put("shell", new AdminHandler_Shell("执行Shell"));
        table.put("adjust_request_worker_size", new AdminHandler_AdjustRequestWorkerSize("调整请求线程池大小"));
        table.put("print_info", new AdminHandler_PrintInfo("打印运行信息"));
        table.put(AdminHandler_ReloadConfig.COMMAND, new AdminHandler_ReloadConfig(
                "立即刷新配置缓存（CommonConfig / PackageStateConfig / 玩法配置版本）；加 kick 参数再让在线用户重新登录"));
        table.put(AdminHandler_ReloadTables.COMMAND, new AdminHandler_ReloadTables(
                "换一份内容表产物（目录或 zip）；加 persist 落盘到配置目录，加 check 只校验"));
        table.put(AdminHandler_ConfigVersion.COMMAND, new AdminHandler_ConfigVersion(
                "查看玩法配置各族的当前版本（客户端按它对版本）"));
        table.put("init_robot", new AdminHandler_InitRobot("初始化机器人"));
        table.put(AdminHandler_WarZoneStatus.COMMAND, new AdminHandler_WarZoneStatus(
                "查看战区状态（远端修订号 / 最新版本 / 本地就绪）"));
        table.put(AdminHandler_PlacementInfo.COMMAND, new AdminHandler_PlacementInfo(
                "查看合服单元归属/代次/状态/租约与路由计数（P0 只读）"));
        return table;
    }

    /** 逆序销毁各处理器；单步失败不打断其余步骤。 */
    static void destroy() {
        // 每个 handler 都是独立的，销毁不要求倒序；但失败必须隔离，否则一个 handler
        // 的清理异常会让后面几个永远不被清理。
        for (AdminHandler adminHandler : HANDLERS.values()) {
            try {
                adminHandler.destroy();
            } catch (Throwable t) {
                MainLogger.defaultLog.error("<AdminCommandDispatcher> destroy admin handler error. handler={}",
                        adminHandler.description, t);
            }
        }
    }

    /**
     * 分发一条管理命令。
     *
     * <p>失败路径必须回包：管理命令的客户端在等应答，不回包的表现是 GM 工具「一直转圈」，
     * 而服务端只有一条日志 —— 排查时会被读成「网络问题」。
     */
    static void dispatch(AdminRequestEvent event) {
        AdminHandler handler = HANDLERS.get(event.cmd);
        if (handler == null) {
            AdminHandler.support().sendResponse(AdminResultCode.UNSUPPORTED, "UNSUPPORT_COMMAND", event.session);
            return;
        }
        try {
            handler.handleEvent(event);
        } catch (Throwable t) {
            MainLogger.defaultLog.error("<AdminCommandDispatcher> execute admin request event error. adminUser={} cmd={} cmdArgs={}",
                    event.user, event.cmd, event.cmdArgs, t);
            AdminHandler.support().sendResponse(AdminResultCode.EXCEPTION, "EXCEPTION", event.session);
        }
    }
}
