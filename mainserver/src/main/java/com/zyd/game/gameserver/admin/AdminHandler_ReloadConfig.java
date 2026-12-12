package com.zyd.game.gameserver.admin;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.module.activity.config.ActivityConfigCaches;
import com.zyd.game.gameserver.peer.ReloadBroadcast;
import com.zyd.game.gameserver.peer.ReloadBroadcastRuntime;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.writebehind.FlushRuntime;

/**
 * {@code reload_config}：<b>立即</b>刷新本进程配置（真配置 {@code CommonConfig} / {@code PackageStateConfig}
 * 与活动配置的玩法配置版本），可选地<b>把在线用户踢下线</b>让他们重新登录拿新版本。
 *
 * <p><b>定位</b>：热更的「手动触发」入口（2026-11-19 重新设计的第一阶段）。周期刷新本来就是
 * 30 秒一次，这条命令解决的是「改完配置不想等」与「刷新一直失败时当场看原因」。
 *
 * <p><b>用法</b>：
 * <ul>
 *   <li>{@code reload_config} —— 只刷新进程内缓存（旧行为，向后兼容）；</li>
 *   <li>{@code reload_config kick} —— 先刷新，<b>刷新成功后</b>再把在线用户全部踢下线
 *       （{@code config_updated} + 「游戏配置已更新，请重新登录获取最新内容。」）；</li>
 *   <li>{@code reload_config broadcast} —— 刷新本进程后，把「刷新了配置」这件事扇出给
 *       <b>nodeconfig 里除本节点外的全部节点</b>（对端各自刷新；没有其它节点时回 {@code broadcast=disabled}）；</li>
 *   <li>{@code reload_config broadcast node=3,5} —— 只扇出给指定节点（地址仍取自 nodeconfig）；</li>
 *   <li>{@code reload_config kick broadcast} —— 上面两件事都做：本地刷新 → 扇出（对端也踢）→ 本地踢。</li>
 * </ul>
 *
 * <p><b>收件人为什么不在配置里</b>：对端地址是部署数据（{@code nodeconfig.peerHostPort}），
 * 库里已经有了。静态清单只会带来「配了但配错」，而配错的表现是「一台都没通知到」。
 * 临时只通知某几台是运维动作，所以做成命令参数。
 *
 * <p><b>顺序是硬要求：先刷新、再踢人</b>。反过来的话玩家重连进来时进程里还是旧配置，
 * 这次发布等于没生效，而运维看到的是「命令成功、人也掉了」。
 * 刷新失败时<b>不踢</b>（回 {@code EXECUTE_FAIL} 并说明），否则玩家会带着旧配置反复重连。
 * 广播同理：<b>本地刷新成功才扇出</b> —— 本地都没刷上却让对端刷了，集群会长期处于不一致状态，
 * 而日志里两次刷新都「成功」。
 *
 * <p><b>为什么广播与踢人是两个独立开关</b>：只改配置不影响在线的玩法（例如只调了后台开关）时，
 * 运维希望刷新并广播、但<b>不</b>把全服踢一遍。合成一个开关就只能二选一。
 *
 * <p><b>任一步失败都要把已完成的部分回出去</b>：刷新已生效、广播三台里挂一台、踢人失败 ——
 * 这些是三种不同的事实。折成一句「失败」，运维只能整批重试，而那会把已刷新的服再刷一遍、
 * 把刚重连回来的玩家再踢一遍。所以应答里始终带刷新摘要，后面按实际发生的步骤逐个追加。
 *
 * <p><b>为什么不把踢人做成默认行为</b>：周期刷新（30 秒）也走同一个缓存，若「刷新即踢人」，
 * 那就会每 30 秒把全服踢一次。踢人只能由人显式触发。
 *
 * <p><b>失败语义</b>：两张表<b>各自尝试</b>，一张失败不影响另一张；任一失败回
 * {@link AdminResultCode#EXECUTE_FAIL}，正文带「哪一张失败 + 原因 + 两个缓存的状态」，
 * GM 不需要再去翻日志。旧快照保持不变（{@code misc.config} 的既有语义）。
 *
 * <p><b>并发</b>：刷新与周期刷新共用缓存的 {@code ReentrantLock}，同时触发只会串行执行，
 * 不会出现「两轮同时换快照」；踢人走 {@code UserService} 的逐用户关闭，重复调用幂等
 * （已在关闭中的用户不会再被计数）。
 */
class AdminHandler_ReloadConfig extends AdminHandler {

    /** 命令字（线上契约，不要改）。 */
    static final String COMMAND = "reload_config";

    /** 触发「刷新后踢人」的参数值（大小写不敏感）。 */
    static final String ARG_KICK = "kick";

    /** 触发「扇出给对端」的参数值（大小写不敏感，可与 {@link #ARG_KICK} 组合）。 */
    static final String ARG_BROADCAST = "broadcast";

    /** 触发「只扇出给指定节点」的参数前缀（{@code node=3} 或 {@code node=3,5}）。 */
    static final String ARG_NODE_PREFIX = "node=";

    AdminHandler_ReloadConfig(String description) {
        super(description);
    }

    @Override
    public void handleEvent(AdminRequestEvent event) {
        boolean kick = hasArg(event.cmdArgs, ARG_KICK);
        boolean broadcast = hasArg(event.cmdArgs, ARG_BROADCAST);
        List<Integer> onlyNodes = new ArrayList<Integer>();
        String nodeArgError = parseNodeArgs(event.cmdArgs, onlyNodes);
        if (nodeArgError != null) {
            // 敲错 node= 参数时不能当成「没指定」而扇出全服：那比不执行更危险。
            sendAdminResponse(AdminResultCode.EXECUTE_FAIL, nodeArgError + "（没有执行任何操作）",
                    event.session);
            return;
        }
        String summary;
        try {
            summary = reloadConfig();
        } catch (RuntimeException e) {
            sendAdminResponse(AdminResultCode.EXECUTE_FAIL, String.valueOf(e.getMessage()), event.session);
            return;
        }
        StringBuilder text = new StringBuilder(summary);
        // 刷库间隔是运营参数，`reload_config` 之后它可能刚变过 —— 顺手把状态回出去，
        // 否则运维要靠翻日志确认「我刷了、间隔现在是多少、有没有积压」。
        text.append(" flush[").append(FlushRuntime.status()).append(']');
        boolean failed = false;
        if (broadcast) {
            failed = !broadcastToPeers(kick, onlyNodes, text);
        }
        if (kick) {
            try {
                text.append(" kicked=").append(kickAllOnlineUsers());
            } catch (RuntimeException e) {
                // 刷新已经生效了，所以这里必须把摘要一起回出去 —— 否则运维会以为「整条命令都没做成」，
                // 再执行一次就会把刚重连回来的玩家又踢一遍。
                failed = true;
                text.append(" kicked=failed（刷新已生效，踢人失败：").append(e.getMessage()).append('）');
            }
        }
        sendAdminResponse(failed ? AdminResultCode.EXECUTE_FAIL : AdminResultCode.SUCCESS, text.toString(),
                event.session);
    }

    /**
     * 把「本进程已刷新」扇出给对端，并把结论追加到 {@code text}。
     *
     * @param onlyNodes 空列表 = 全部对端；非空 = 只通知这些节点（地址仍取自 nodeconfig）
     * @return {@code true} = 广播这一步骤真的做成了（没有收件人算没做成：运维明确要求了广播，不能回成功）
     */
    private boolean broadcastToPeers(boolean kick, List<Integer> onlyNodes, StringBuilder text) {
        Optional<ReloadBroadcast> current = broadcast();
        if (current.isEmpty()) {
            text.append(" broadcast=disabled（本进程没有安装广播能力：只刷了自己）");
            return false;
        }
        if (!current.get().enabled()) {
            // 拓扑里只有本节点：没有要通知的人。
            text.append(" broadcast=disabled（nodeconfig 里没有其它节点：本进程只接受别人的广播，不扇出）");
            return false;
        }
        ReloadBroadcast.Outcome outcome;
        try {
            outcome = onlyNodes.isEmpty()
                    ? current.get().broadcast(kick)
                    : current.get().broadcastToNodes(onlyNodes, kick);
        } catch (RuntimeException e) {
            text.append(" broadcast=failed（刷新已生效，扇出失败：").append(e.getMessage()).append('）');
            return false;
        }
        text.append(' ').append(outcome.summary()).append(outcome.detail());
        return outcome.failedCount() == 0;
    }

    /**
     * 解析 {@code node=3,5} 参数（追加到 {@code nodeIds}）。
     *
     * @return {@code null} = 合法（可能没指定，那就是空列表）；非空 = 错误说明
     */
    private static String parseNodeArgs(String[] cmdArgs, List<Integer> nodeIds) {
        if (cmdArgs == null) {
            return null;
        }
        for (String raw : cmdArgs) {
            if (raw == null) {
                continue;
            }
            String arg = raw.trim();
            if (!arg.toLowerCase(java.util.Locale.ROOT).startsWith(ARG_NODE_PREFIX)) {
                continue;
            }
            String csv = arg.substring(ARG_NODE_PREFIX.length()).trim();
            if (csv.isEmpty()) {
                return "node= 后面没有节点 id";
            }
            for (String part : csv.split(",")) {
                String text = part.trim();
                if (text.isEmpty()) {
                    continue;
                }
                try {
                    int nodeId = Integer.parseInt(text);
                    if (nodeId <= 0) {
                        return "node= 里的节点 id 必须为正：" + text;
                    }
                    nodeIds.add(nodeId);
                } catch (NumberFormatException e) {
                    return "node= 里的「" + text + "」不是整数";
                }
            }
        }
        return null;
    }

    /** 刷新进程内配置（真配置见 {@link ConfigCaches#reloadNow()}，活动配置见
     * {@link ActivityConfigCaches#reloadNow()}）；用例覆写它以构造失败分支。 */
    String reloadConfig() {
        return ConfigCaches.reloadNow() + " " + ActivityConfigCaches.reloadNow();
    }

    /**
     * 取本进程的广播能力（生产实现见 {@link ReloadBroadcastRuntime#current()}）。
     *
     * <p><b>为什么是可覆写实例方法</b>：同 {@link #kickAllOnlineUsers()} —— 用例不该为了测
     * 「广播失败也要把刷新摘要回出去」而真的去连一台 gRPC 对端。
     *
     * @return 空 = 没配置广播（单服部署的常态）
     */
    Optional<ReloadBroadcast> broadcast() {
        return ReloadBroadcastRuntime.current();
    }

    /**
     * 把在线用户全部踢下线（生产实现走 {@link UserService}）。
     *
     * <p><b>为什么是实例方法而不是静态调用</b>：{@code UserService} / {@code UserManager} 是进程单例，
     * 类初始化就会去读 {@code ServerEngine} 配置 —— 用例里引用它们会把引擎拉起来（未初始化直接 NPE）。
     * 留一个可覆写的实例方法，用例才能在不碰全局状态的前提下断言「刷新失败时不踢人」这条顺序。
     */
    int kickAllOnlineUsers() {
        return UserService.instance.kickOutAllOnlineUsersForConfigUpdate();
    }

    private static boolean hasArg(String[] cmdArgs, String expected) {
        if (cmdArgs == null) {
            return false;
        }
        for (String arg : cmdArgs) {
            if (arg != null && expected.equalsIgnoreCase(arg.trim())) {
                return true;
            }
        }
        return false;
    }
}
