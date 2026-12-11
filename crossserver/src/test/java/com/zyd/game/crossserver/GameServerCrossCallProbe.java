package com.zyd.game.crossserver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGatewayConfig;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;

/**
 * <b>四进程端到端里的「游戏服」进程</b>：用生产装配入口起多路跨服网关，并周期性地打跨服分片。
 *
 * <h2>为什么它必须是一台独立进程</h2>
 * 要验的是「游戏服侧的网关能不能打到跨服分片」，而 {@code CrossServerRouterGateway} 的装配
 * （{@link CrossServerRouterGateway#startIfConfigured}）按系统属性决定建不建、按控制面拉路由表 ——
 * 这些行为只有在<b>真的起一个 JVM、真的给一份配置文件</b>时才成立：同进程 new 一个网关
 * 证明不了属性转发，也证明不了「控制面是另一个进程」这个部署前提。
 *
 * <h2>为什么它自己不读库、不装引擎</h2>
 * 游戏服对跨服的全部认知都来自控制面的 gRPC（承载方案 + 节点目录 + 战区快照）。
 * 这里刻意不带库连接：一旦它偷偷读库，用例就分不清「路由是控制面给的」还是「自己算的」。
 *
 * <h2>输出是协议行</h2>
 * 父进程靠这些行判读「路由到了谁、调用成功没有、刷新了几次」，所以它们必须稳定可解析：
 * <ul>
 *   <li>{@code [GameServerCaller] READY purposes=… refreshes=…} —— 首次拉表完成；</li>
 *   <li>{@code [GameServerCaller] CALL purpose=… zone=… group=… owner=… epoch=… status=… reason=… refreshes=… echo=…}
 *       —— 一次调用；{@code owner/group/epoch} 是<b>调用前</b>解析出的路由意图
 *       （{@code call} 内部可能因 {@code NOT_OWNER} 触发刷新，所以调用前取才是「这次请求打给了谁」）；</li>
 *   <li>{@code [GameServerCaller] LOG …} —— 网关自己的结构化日志（事件名是契约，
 *       例如 {@code crossserver.router.not_owner}）。</li>
 * </ul>
 *
 * <p><b>不自动重发</b>：调用失败就原样打一行，下一轮是<b>另一次</b>调用 —— 这与网关
 * 「绝不自动重发（跨服操作可能非幂等）」的约定一致，用例据此能把「刷新后恢复」与「偷偷重试」分开。
 *
 * <p><b>并发</b>：单线程循环；网关内部的路由表是不可变快照，无需额外同步。
 */
public final class GameServerCrossCallProbe {

    /** 就绪行（首次拉表完成）。 */
    static final String READY_PREFIX = "[GameServerCaller] READY ";

    /** 一次调用的协议行。 */
    static final String CALL_PREFIX = "[GameServerCaller] CALL ";

    /** 网关结构化日志的转发前缀。 */
    static final String LOG_PREFIX = "[GameServerCaller] LOG ";

    static final String FAIL_PREFIX = "[GameServerCaller] FAIL ";

    static final String STOPPED_LINE = "[GameServerCaller] STOPPED";

    /**
     * 缺省打哪个操作：跨服宿主的测试玩法把负载原样回显（见 {@link TestFeatureModule}）。
     *
     * <p>可用 {@code --operation=} / {@code --operation2=} 覆写：一个进程托管两个玩法时，
     * 操作名必须各不相同（宿主把两个模块的操作登记进同一张表，撞名直接拒绝启动）。
     */
    private static final String OPERATION = "e2e.ping";

    private GameServerCrossCallProbe() {
    }

    public static void main(String[] args) throws Exception {
        String purpose = null;
        List<Integer> zones = new ArrayList<>();
        String purpose2 = null;
        List<Integer> zones2 = new ArrayList<>();
        String operation = OPERATION;
        String operation2 = OPERATION;
        long intervalMs = 400L;
        long seconds = 120L;
        for (String arg : args) {
            if (arg.startsWith("--purpose=")) {
                purpose = arg.substring("--purpose=".length()).trim();
            } else if (arg.startsWith("--zones=")) {
                for (String token : arg.substring("--zones=".length()).split(",")) {
                    String value = token.trim();
                    if (!value.isEmpty()) {
                        zones.add(Integer.valueOf(value));
                    }
                }
            } else if (arg.startsWith("--purpose2=")) {
                purpose2 = arg.substring("--purpose2=".length()).trim();
            } else if (arg.startsWith("--zones2=")) {
                for (String token : arg.substring("--zones2=".length()).split(",")) {
                    String value = token.trim();
                    if (!value.isEmpty()) {
                        zones2.add(Integer.valueOf(value));
                    }
                }
            } else if (arg.startsWith("--operation=")) {
                operation = arg.substring("--operation=".length()).trim();
            } else if (arg.startsWith("--operation2=")) {
                operation2 = arg.substring("--operation2=".length()).trim();
            } else if (arg.startsWith("--intervalMs=")) {
                intervalMs = Long.parseLong(arg.substring("--intervalMs=".length()).trim());
            } else if (arg.startsWith("--seconds=")) {
                seconds = Long.parseLong(arg.substring("--seconds=".length()).trim());
            } else {
                System.out.println(FAIL_PREFIX + "不认识的参数：" + arg);
                System.exit(2);
                return;
            }
        }
        if (purpose2 != null && (purpose2.isBlank() || zones2.isEmpty())) {
            System.out.println(FAIL_PREFIX + "给了 --purpose2= 就必须同时给 --zones2=（否则第二个用途什么都不打）");
            System.exit(2);
            return;
        }
        if (purpose == null || purpose.isBlank() || zones.isEmpty()) {
            System.out.println(FAIL_PREFIX + "必须给 --purpose=… 与 --zones=…");
            System.exit(2);
            return;
        }

        LogSink sink = GameServerCrossCallProbe::forward;
        Optional<CrossServerRouterGateway> started = CrossServerRouterGateway.startIfConfigured(sink);
        if (started.isEmpty()) {
            System.out.println(FAIL_PREFIX + "未设置 -D" + CrossServerRouterGatewayConfig.CONFIG_PATH_PROPERTY
                    + "，本进程没有跨服网关可起（游戏服侧必须显式转发该属性）");
            System.exit(3);
            return;
        }

        CrossServerRouterGateway gateway = started.get();
        System.out.println(READY_PREFIX + "purposes=" + String.join(",", gateway.readyPurposes())
                + " refreshes=" + gateway.refreshCount());
        long deadline = System.currentTimeMillis() + seconds * 1_000L;
        try {
            while (System.currentTimeMillis() < deadline) {
                for (int zone : zones) {
                    callOnce(gateway, purpose, operation, zone);
                }
                if (purpose2 != null) {
                    for (int zone : zones2) {
                        callOnce(gateway, purpose2, operation2, zone);
                    }
                }
                Thread.sleep(intervalMs);
            }
        } finally {
            gateway.close();
        }
        System.out.println(STOPPED_LINE);
    }

    /**
     * 打一次，并打一行协议行。
     *
     * <p>路由意图在<b>调用前</b>取：{@code call} 收到 {@code NOT_OWNER} 会在返回前刷新路由表，
     * 调用后取到的已经是新表 —— 那样就看不出「这次请求打给了旧主」。
     */
    private static void callOnce(CrossServerRouterGateway gateway, String purpose, String operation, int zone) {
        Optional<CrossServerRouterGateway.Route> before = gateway.route(purpose, zone);
        PeerCallReply reply;
        RuntimeException transportError = null;
        try {
            reply = gateway.call(purpose, zone, operation, new byte[] {(byte) zone});
        } catch (RuntimeException e) {
            // 传输故障（对端进程没了 / 端口不通）是「没拿到结论」，不是「拿到了失败结论」：
            // 网关按契约抛异常（它不替调用方重试，跨服操作可能不幂等）。
            // 探针必须自己接住并打一行 —— 否则宿主一崩，游戏服进程也跟着崩，
            // 「游戏服在接管后自动恢复」就无从观察了。
            transportError = e;
            reply = new PeerCallReply(PeerStatus.FAILED, "TRANSPORT", new byte[0],
                    e.getClass().getSimpleName() + " - " + e.getMessage(), Map.of());
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("purpose", purpose);
        fields.put("zone", Integer.toString(zone));
        fields.put("group", before.map(route -> Integer.toString(route.groupIndex())).orElse("-"));
        fields.put("owner", before.map(CrossServerRouterGateway.Route::ownerNodeId).orElse("-"));
        fields.put("epoch", before.map(route -> Long.toString(route.ownerEpoch())).orElse("-"));
        fields.put("status", reply.status().name());
        if (transportError != null) {
            // 传输故障没有服务端结论，原因码固定写 TRANSPORT（与真结论的原因码区分开）。
            fields.put("reason", "TRANSPORT");
        }
        fields.putIfAbsent("reason", reply.reason().isEmpty() ? "-" : reply.reason());
        fields.put("refreshes", Long.toString(gateway.refreshCount()));
        fields.put("echo", reply.payload().length == 0 ? "-" : Byte.toString(reply.payload()[0]));
        StringBuilder line = new StringBuilder(CALL_PREFIX);
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            if (line.length() > CALL_PREFIX.length()) {
                line.append(' ');
            }
            line.append(entry.getKey()).append('=').append(entry.getValue());
        }
        System.out.println(line);
    }

    /** 网关日志原样转发成一行（事件名与字段是契约，父进程按它断言「走的是哪条分支」）。 */
    private static void forward(LogLevel level, String event, Map<String, Object> fields) {
        System.out.println(LOG_PREFIX + "level=" + level + " event=" + event + " fields=" + fields);
    }
}
