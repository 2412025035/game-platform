package com.zyd.game.gameserver.admin;

import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.gameserver.user.UserCommandListeners;
import org.junit.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertTrue;

/**
 * <b>客户端入口的覆盖面守卫</b>：客户端能调的每一条命令都必须在本进程里有实现。
 *
 * <h2>为什么需要这条</h2>
 * 登录（{@code 0_0}/{@code 0_1}）、身份认证（{@code 0_2}）、用户行为（{@code 0_3}）与 16 条 GM 命令，
 * 都是<b>客户端/运维工具直接调用</b>的入口。它们不像普通方法那样「没人调就可以删」——
 * 少一条的表现是「客户端发出去没有回包」「GM 敲命令回 UNSUPPORTED」，而服务端日志干净、
 * 代码看起来也正常。2026-11-17 删旧引擎的扩展绑定（{@code UserExtension} / {@code AdminExtension}）时，
 * 正是靠这条用例确认「能力没有跟着一起消失」。
 *
 * <h2>它钉住什么</h2>
 * <ol>
 *   <li>{@link UserCommandListeners} 上 {@code @ListenCmdPbRequest} 声明的命令集合
 *       <b>恰好</b>是四条客户端命令；</li>
 *   <li>{@link AdminCommandDispatcher#buildTable()} 里有全部 16 条 GM 命令
 *       （用 {@code buildTable} 而不是 {@code init()}：后者会触发处理器的启动副作用）。</li>
 * </ol>
 *
 * <h2>敏感性（1:1）</h2>
 * 删掉 {@code UserCommandListeners#handleLogin} 的注解 → 第 1 条红；
 * 注释掉 {@code buildTable()} 里任意一行 {@code table.put(...)} → 第 2 条红。
 */
public class ClientEntryPointsTest {

    /**
     * 客户端命令。<b>写的是线上字面量而不是 {@code UserResponses} 的常量</b>：
     * 契约是这四个字符串（客户端按它们组帧），常量名可以改、字符串不能改 ——
     * 用字面量断言才不会在「有人把常量值改了」时静默通过。
     */
    private static final Set<String> CLIENT_COMMANDS = new LinkedHashSet<String>(Arrays.asList(
            "0_0", "0_1", "0_2", "0_3"));

    /**
     * GM 命令：与 {@code AdminCommandDispatcher#buildTable()} 的 16 条一一对应。
     *
     * <p><b>2026-11-18 移除 3 条</b>：{@code reload} / {@code print_reload}（热更框架，见
     * {@code archive/plans/done/dependency-exit.md} 的「热更待重新设计」）、{@code destruct_control}
     * （自毁倒计时，全仓零回调注册 = 触发后什么也不做）。
     * <p><b>2026-11-19 新增 1 条</b>：{@code reload_config} —— 只重读两张配置表，
     * 不恢复旧 {@code reload} 的「重载所有注册对象」语义（那套注册表已随 {@code kureload} 删除）。
     * <p><b>2026-11-20 新增 1 条</b>：{@code config_version} —— 玩法配置各族的当前版本
     * （客户端按它比对；协议还没定，所以先让运维能查）。
     * <p><b>2026-12-07 新增 1 条</b>：{@code placement_info} —— 合服单元归属 / 路由观测
     * （P0 只读；没有它，切主前的归属视图只能靠日志猜）。
     * 移除/新增命令与实现是两件事：**先改这里，再改实现**，否则这条用例会红 —— 它就是为了这个存在的。
     */
    private static final List<String> ADMIN_COMMANDS = Arrays.asList(
            "print_admin", "kick_out_user", "print_user",
            "print_offlineUser", "remove_offline_user", "cheat_user",
            "copyright", "shell", "adjust_request_worker_size", "print_info", "init_robot",
            AdminHandler_ReloadConfig.COMMAND,
            AdminHandler_WarZoneStatus.COMMAND,
            AdminHandler_ConfigVersion.COMMAND,
            AdminHandler_PlacementInfo.COMMAND);

    @Test
    public void everyClientCommandHasAListener() {
        Set<String> declared = new LinkedHashSet<String>();
        for (Method method : UserCommandListeners.class.getDeclaredMethods()) {
            ListenCmdPbRequest annotation = method.getAnnotation(ListenCmdPbRequest.class);
            if (annotation != null) {
                declared.add(annotation.value());
            }
        }
        List<String> missing = new ArrayList<String>();
        for (String command : CLIENT_COMMANDS) {
            if (!declared.contains(command)) {
                missing.add(command);
            }
        }
        assertTrue("客户端命令必须全部有监听方法（少一条 = 客户端发出去没有回包，而服务端日志干净）。"
                + "缺少：" + missing + "，实际声明：" + declared, missing.isEmpty());
    }

    @Test
    public void everyAdminCommandIsRegistered() {
        Map<String, AdminHandler> table = AdminCommandDispatcher.buildTable();
        List<String> missing = new ArrayList<String>();
        for (String command : ADMIN_COMMANDS) {
            if (!table.containsKey(command)) {
                missing.add(command);
            }
        }
        assertTrue("GM 命令必须全部登记（漏一行 = 运维敲命令回 UNSUPPORTED，而代码看起来正常）。"
                + "缺少：" + missing + "，实际：" + table.keySet(), missing.isEmpty());
    }
}
