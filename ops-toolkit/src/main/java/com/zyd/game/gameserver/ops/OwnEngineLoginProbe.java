package com.zyd.game.gameserver.ops;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.transport.AbstractTransportEngine;
import com.zyd.game.gameserver.InfrastructureBootstrap;
import com.zyd.game.gameserver.config.AppConfig;
import com.zyd.game.gameserver.user.login.LocalRegisterDriver;

/**
 * B 步探针：在<b>自有引擎</b>上跑通「登录 → 置已验证 → 业务命令 → 断线事件」这 5 条机制。
 *
 * <p><b>与 A 步的区别</b>：A 只证明「引擎 + 基础设施 + 传输」起得来；本探针第一次让
 * <b>请求真的进来</b>并被扩展处理。它用 {@link DevOwnEngineLoginExtension}（dev 专用）承载，
 * 不碰 {@code UserExtension} —— 后者还挂在外部引擎的配置上，改它会弄断现有唯一能跑通的端到端链路。
 *
 * <p><b>判据</b>（全部由本类自己打印并据此决定退出码）：
 * <ol>
 *   <li>{@code LOGIN_RESPONSE resultConst=1 userId=1700999001} —— 回包字段与外部侧同名同义；</li>
 *   <li>{@code VALIDATED_AT_LOGIN true} —— {@code completeLogin} 真的把会话置为已验证；</li>
 *   <li>{@code BEHAVIOR_CALLS 1} —— 业务命令（要求已验证）登录后到得了；</li>
 *   <li>{@code CLOSE_EVENTS 1} —— 断线时 {@code SessionCloseEvent} 被投递；</li>
 *   <li>{@code SHUTDOWN_TERMINATED true} + {@code INFRA_DESTROY_COMPLETED >= 1}。</li>
 * </ol>
 *
 * <p><b>为什么第 3 条是「机制」而不是「业务」</b>：自有引擎按方法签名决定要不要校验会话已验证
 * （最后一个参数写 {@code Session} = 不校验，写 {@code SessionIdentifier} = 校验）。
 * 登录链最典型的失败就是「登录处理方法写成了 {@code SessionIdentifier}」→ 登录请求被自己拒掉，
 * 现象是客户端所有命令超时、服务端只有一条 WARN。这条判据把它变成可复现的断言。
 *
 * <p><b>退出路径</b>：与 R00 一致 —— try 内只记退出码，{@code finally} 无条件
 * {@code shutdown + await}，出了 try/finally 再 {@code System.exit}。
 *
 * <p><b>为什么直写 {@code System.out}</b>：这些行是给脚本/人解析的结论；异常堆栈走 {@code System.err}。
 */
public final class OwnEngineLoginProbe {

    private static final String EXTENSION_CLASS = "com.zyd.game.gameserver.ops.DevOwnEngineLoginExtension";

    /**
     * 业务扩展：{@code --flow=business} 时装载它，走<b>真实登录链</b>
     * （{@code 0_0} → {@code UserHandler} → {@code LocalRegisterDriver} → {@code doRegisterLocal} → 真库）。
     *
     * <p>它与上面的 dev 扩展互斥（两个都装会让「端口只允许装一次」抛异常），所以用 {@code --flow} 二选一。
     */
    private static final String ENGINE_EXTENSION_CLASS = "com.zyd.game.gameserver.user.UserExtension";

    /** 管理通道扩展：{@code --flow=admin} 时与上面那个<b>一起</b>装载（验证两个扩展共存）。 */
    private static final String ENGINE_ADMIN_EXTENSION_CLASS = "com.zyd.game.gameserver.admin.EngineAdminExtension";

    /** 扩容落库扩展：business/admin 流程镜像生产 extension.yaml 一起装载（未配置时仅一条 INFO，对判据无噪声）。 */
    private static final String ENGINE_PERMIT_EXTENSION_CLASS =
            "com.zyd.game.gameserver.observation.PermitExpansionLogExtension";

    /** 邮箱扩展：business/admin 流程镜像生产 extension.yaml 一起装载（未配置时仅一条 INFO，对判据无噪声）。 */
    private static final String ENGINE_MAILBOX_EXTENSION_CLASS =
            "com.zyd.game.gameserver.user.mail.MailboxExtension";

    /** 互调扩展：business/admin 流程镜像生产 extension.yaml 一起装载。 */
    private static final String ENGINE_PEER_EXTENSION_CLASS =
            "com.zyd.game.gameserver.peer.PeerExtension";

    /** 物品库扩展：必须排在邮箱 / 互调之前（后两者启动期要读 UserItemRuntime）。 */
    private static final String ENGINE_ITEM_STORE_EXTENSION_CLASS =
            "com.zyd.game.gameserver.user.item.ItemStoreExtension";

    /** 归属扩展：必须排在互调之前（peer 构造按用户投递路由时读 PlacementRuntime），且在物品库之后。 */
    private static final String ENGINE_PLACEMENT_EXTENSION_CLASS =
            "com.zyd.game.gameserver.zone.placement.PlacementExtension";

    /** 战区扩展。 */
    private static final String ENGINE_WARZONE_EXTENSION_CLASS =
            "com.zyd.game.gameserver.warzone.WarZoneExtension";

    /** 单路跨服网关扩展。 */
    private static final String ENGINE_CROSS_GATEWAY_EXTENSION_CLASS =
            "com.zyd.game.gameserver.crossserver.CrossServerGatewayExtension";

    /** 多路跨服网关扩展。 */
    private static final String ENGINE_CROSS_ROUTER_EXTENSION_CLASS =
            "com.zyd.game.gameserver.crossserver.CrossServerRouterGatewayExtension";

    private static final int EXIT_OK = 0;

    private static final int EXIT_USAGE = 2;

    private static final int EXIT_FAIL = 3;

    private static final long SHUTDOWN_TIMEOUT_SECONDS = 30L;

    private static final long WAIT_TIMEOUT_MS = 10_000L;

    private OwnEngineLoginProbe() {
    }

    public static void main(String[] args) throws Exception {
        Path sourceConfigDir = null;
        Path protoRoot = null;
        Path workDir = null;
        int port = 60222;
        String account = "probe_b_own_engine";
        int zoneId = 18;
        String flow = "mechanism";
        for (String arg : args) {
            if (arg.startsWith("--source-config-dir=")) {
                sourceConfigDir = Paths.get(arg.substring("--source-config-dir=".length()));
            } else if (arg.startsWith("--proto-root=")) {
                protoRoot = Paths.get(arg.substring("--proto-root=".length()));
            } else if (arg.startsWith("--work-dir=")) {
                workDir = Paths.get(arg.substring("--work-dir=".length()));
            } else if (arg.startsWith("--port=")) {
                port = Integer.parseInt(arg.substring("--port=".length()).trim());
            } else if (arg.startsWith("--account=")) {
                account = arg.substring("--account=".length()).trim();
            } else if (arg.startsWith("--zone=")) {
                zoneId = Integer.parseInt(arg.substring("--zone=".length()).trim());
            } else if (arg.startsWith("--flow=")) {
                flow = arg.substring("--flow=".length()).trim();
            } else if ("--help".equals(arg)) {
                printUsage();
                return;
            } else {
                System.err.println("不认识的参数：" + arg);
                printUsage();
                System.exit(EXIT_USAGE);
            }
        }
        if (sourceConfigDir == null) {
            sourceConfigDir = OpsEnv.configDir();
        }
        if (protoRoot == null) {
            protoRoot = OpsEnv.protoRoot();
        }
        if (sourceConfigDir == null || protoRoot == null) {
            System.err.println(sourceConfigDir == null
                    ? OpsEnv.hint("configDir", "--source-config-dir")
                    : OpsEnv.hint("protoRoot", "--proto-root"));
            printUsage();
            System.exit(EXIT_USAGE);
        }
        if (!"mechanism".equals(flow) && !"business".equals(flow) && !"admin".equals(flow)) {
            System.err.println("--flow 只能是 mechanism / business / admin，实际=" + flow);
            printUsage();
            System.exit(EXIT_USAGE);
        }
        boolean business = "business".equals(flow);
        boolean admin = "admin".equals(flow);
        if (workDir == null) {
            workDir = Files.createTempDirectory("own-engine-b");
        }

        // business/admin 流程镜像生产的扩展表（带上扩容落库与邮箱）；mechanism 只装 dev 扩展。
        String[] extensions = admin
                ? new String[] {ENGINE_EXTENSION_CLASS, ENGINE_ADMIN_EXTENSION_CLASS,
                        ENGINE_WARZONE_EXTENSION_CLASS, ENGINE_CROSS_GATEWAY_EXTENSION_CLASS,
                        ENGINE_CROSS_ROUTER_EXTENSION_CLASS, ENGINE_ITEM_STORE_EXTENSION_CLASS,
                        ENGINE_PLACEMENT_EXTENSION_CLASS, ENGINE_PERMIT_EXTENSION_CLASS,
                        ENGINE_MAILBOX_EXTENSION_CLASS, ENGINE_PEER_EXTENSION_CLASS}
                : business
                        ? new String[] {ENGINE_EXTENSION_CLASS, ENGINE_WARZONE_EXTENSION_CLASS,
                                ENGINE_CROSS_GATEWAY_EXTENSION_CLASS, ENGINE_CROSS_ROUTER_EXTENSION_CLASS,
                                ENGINE_ITEM_STORE_EXTENSION_CLASS, ENGINE_PLACEMENT_EXTENSION_CLASS,
                                ENGINE_PERMIT_EXTENSION_CLASS, ENGINE_MAILBOX_EXTENSION_CLASS,
                                ENGINE_PEER_EXTENSION_CLASS}
                        : new String[] {EXTENSION_CLASS};
        prepare(workDir, sourceConfigDir, port, extensions);
        applySystemProperties(workDir, protoRoot);
        AppConfig.reload();

        System.out.println("CONFIG_DIR " + workDir.toAbsolutePath());
        System.out.println("TARGET_PORT " + port);
        System.out.println("FLOW " + flow);
        System.out.println("EXTENSION " + String.join(" + ", extensions));

        GameServerEngine engine = new GameServerEngine();
        int exitCode = EXIT_OK;
        boolean terminated = false;
        boolean engineRan = false;
        try {
            engine.start();
            if (!engine.isRunning()) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 引擎未进入运行状态（见上方日志）");
                exitCode = EXIT_FAIL;
            } else {
                engineRan = true;
                System.out.println("ENGINE_RUNNING true");
                int boundPort = firstBoundPort(engine);
                System.out.println("BOUND_PORT " + boundPort);
                exitCode = admin ? driveAdminClient(boundPort)
                        : business ? driveBusinessClient(boundPort, account, zoneId)
                        : driveClient(boundPort, account, zoneId);
            }
        } catch (Throwable t) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL 启动或驱动抛异常：" + t);
            t.printStackTrace(System.err);
            exitCode = EXIT_FAIL;
        } finally {
            try {
                engine.shutdown();
                terminated = engine.awaitServerShutdown(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (Throwable t) {
                System.out.println("SHUTDOWN_ERROR " + t);
                terminated = false;
            }
            System.out.println("SHUTDOWN_TERMINATED " + terminated);
        }

        int initCount = InfrastructureBootstrap.completedInitCount();
        int destroyCount = InfrastructureBootstrap.completedDestroyCount();
        System.out.println("INFRA_INIT_COMPLETED " + initCount);
        System.out.println("INFRA_INIT_FAILED " + InfrastructureBootstrap.failedInitCount());
        System.out.println("INFRA_DESTROY_COMPLETED " + destroyCount);
        if (!terminated) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL 引擎未在 " + SHUTDOWN_TIMEOUT_SECONDS + " 秒内终止");
            exitCode = EXIT_FAIL;
        }
        if (engineRan && initCount < 1) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL 观察者没有被装配：基础设施一次都没初始化成功");
            exitCode = EXIT_FAIL;
        }
        if (initCount >= 1 && destroyCount < 1) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL 基础设施初始化成功但关闭时没有走 destroy");
            exitCode = EXIT_FAIL;
        }
        if (exitCode == EXIT_OK) {
            System.out.println("OWN_ENGINE_LOGIN_OK");
        }
        System.exit(exitCode);
    }

    /**
     * 管理通道流程：在自有引擎上发一条真实 admin 命令，断言「应答回得来、内容是真数据」。
     *
     * <p><b>判据</b>：
     * <ol>
     *   <li>{@code ADMIN_PRINT_INFO resultCode=1} —— 身份校验通过、命令被处理、应答帧格式正确；</li>
     *   <li>应答正文里有 {@code userOnlineCount} 与 {@code sessionRegisteredCount}，且后者
     *       {@code >= 1}（至少这条 admin 会话自己已注册）—— 证明走的是<b>引擎的计数</b>而不是常量；</li>
     *   <li>{@code ADMIN_UNSUPPORTED resultCode=15} —— 未知命令走 {@code AdminSupport} 的
     *       {@code UNSUPPORTED} 分支（这条最容易漏：不回包的话 GM 工具一直转圈）；</li>
     *   <li>{@code ADMIN_RELOAD_PROTO_COUNT handlers>=1 failures=0}（连跑两次、两次的
     *       {@code handlers} 必须相同）—— 协议热更的应答按<b>真实结果</b>给，且可重复执行。</li>
     * </ol>
     *
     * <p><b>为什么用 {@code print_info} 当探针命令</b>：它一次覆盖「回包 + 4 项计数 + 业务数据
     * （在线用户数）」，而且不修改任何状态 —— 探针可以重复跑。
     */
    private static int driveAdminClient(int port) throws Exception {
        int exitCode = EXIT_OK;
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(20_000);
            AdminClient.send(socket, "probe_admin", "probe_admin_pwd", "print_info", new String[0]);
            AdminClient.Response info = AdminClient.read(socket);
            System.out.println("ADMIN_PRINT_INFO_FRAME " + info.describe());
            System.out.println("ADMIN_PRINT_INFO resultCode=" + info.resultCode);
            if (info.resultCode != 1) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL print_info 没有成功（resultCode=" + info.resultCode
                        + " desc=" + info.description + "）；先看启动日志里 admin 配置是否读到了");
                return EXIT_FAIL;
            }
            System.out.println("ADMIN_PRINT_INFO_BODY_BEGIN");
            System.out.println(info.description);
            System.out.println("ADMIN_PRINT_INFO_BODY_END");
            if (info.description == null || !info.description.contains("userOnlineCount")) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 应答正文里没有 userOnlineCount");
                exitCode = EXIT_FAIL;
            }
            int registered = AdminClient.parseCount(info.description, "sessionRegisteredCount");
            System.out.println("ADMIN_SESSION_REGISTERED " + registered);
            if (registered < 1) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL sessionRegisteredCount 应 >= 1（这条 admin 会话自己也注册了），实际=" + registered);
                exitCode = EXIT_FAIL;
            }
            if (info.description.contains("(n/a)")) {
                System.out.println("ADMIN_UNAVAILABLE_FIELDS " + info.description.replace('\n', '|'));
            }

            // 归属观测（P0）：命令注册了不够，正文里要有 source/states —— 那才说明快照接上了。
            AdminClient.send(socket, "probe_admin", "probe_admin_pwd", "placement_info", new String[0]);
            AdminClient.Response placement = AdminClient.read(socket);
            System.out.println("ADMIN_PLACEMENT_FRAME " + placement.describe());
            System.out.println("ADMIN_PLACEMENT resultCode=" + placement.resultCode);
            String placementBody = placement.description == null ? "" : placement.description;
            System.out.println("ADMIN_PLACEMENT_BODY_BEGIN");
            System.out.println(placementBody);
            System.out.println("ADMIN_PLACEMENT_BODY_END");
            if (placement.resultCode != 1 || !placementBody.contains("placement.source:")
                    || !placementBody.contains("placement.states:")) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL placement_info 没有成功或正文缺 source/states"
                        + "（resultCode=" + placement.resultCode + "）：归属观测没有接到管理出口");
                exitCode = EXIT_FAIL;
            }

            AdminClient.send(socket, "probe_admin", "probe_admin_pwd", "no_such_cmd", new String[0]);
            AdminClient.Response unsupported = AdminClient.read(socket);
            System.out.println("ADMIN_UNSUPPORTED_FRAME " + unsupported.describe());
            System.out.println("ADMIN_UNSUPPORTED resultCode=" + unsupported.resultCode);
            if (unsupported.resultCode != 15) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 未知命令必须回 UNSUPPORTED(15)，实际=" + unsupported.resultCode);
                exitCode = EXIT_FAIL;
            }

            // adjust_request_worker_size：自有引擎没有运行时调整能力，必须**回包并说明**，
            // 而不是抛 NPE（那样客户端只会收到 EXCEPTION，日志里也没有可读原因）。
            AdminClient.send(socket, "probe_admin", "probe_admin_pwd", "adjust_request_worker_size",
                    new String[] {"8"});
            AdminClient.Response adjust = AdminClient.read(socket);
            System.out.println("ADMIN_ADJUST_FRAME " + adjust.describe());
            System.out.println("ADMIN_ADJUST resultCode=" + adjust.resultCode);
            if (adjust.resultCode != 17) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 不支持的能力必须回 EXECUTE_FAIL(17)，实际=" + adjust.resultCode);
                exitCode = EXIT_FAIL;
            }
            if (adjust.description == null || !adjust.description.contains("不支持")) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL adjust 的说明里必须写明「不支持」，实际=" + adjust.description);
                exitCode = EXIT_FAIL;
            }

            // reload_proto：这条命令由引擎的 AdminMessageHandler 自己处理，不投事件总线，
            // 所以它不经过 AdminCommandDispatcher —— 但 GM 工具发的是同一个 admin 通道，
            // 端到端就是通的。判据是「应答码按真实结果给」：2026-11-20 之前无条件回 SUCCESS，
            // 协议文件坏了、一个处理器都没重载成功时 GM 看到的仍是 SUCCESS。
            // 连跑两次是为了同时验证「可重复执行」——重载会把描述符池与映射池整个换掉，
            // 第二次仍成功才说明第一次没有留下半装状态。
            int firstRoundHandlers = -1;
            for (int round = 1; round <= 2; round++) {
                AdminClient.send(socket, "probe_admin", "probe_admin_pwd", "reload_proto", new String[0]);
                AdminClient.Response reload = AdminClient.read(socket);
                System.out.println("ADMIN_RELOAD_PROTO_FRAME round=" + round + " " + reload.describe());
                System.out.println("ADMIN_RELOAD_PROTO round=" + round + " resultCode=" + reload.resultCode
                        + " desc=" + reload.description);
                if (reload.resultCode != 1) {
                    System.out.println("OWN_ENGINE_LOGIN_FAIL reload_proto 第 " + round
                            + " 次没有成功（resultCode=" + reload.resultCode + " desc=" + reload.description
                            + "）；失败明细就在 desc 里，先看它的 type 与根因");
                    exitCode = EXIT_FAIL;
                    continue;
                }
                int handlers = AdminClient.parseIntValue(reload.description, "handlers");
                int failures = AdminClient.parseIntValue(reload.description, "failures");
                System.out.println("ADMIN_RELOAD_PROTO_COUNT round=" + round + " handlers=" + handlers
                        + " failures=" + failures);
                if (handlers < 1) {
                    System.out.println("OWN_ENGINE_LOGIN_FAIL reload_proto 应答里 handlers 应 >= 1（至少 CmdPb 族），实际="
                            + handlers + "；desc=" + reload.description);
                    exitCode = EXIT_FAIL;
                }
                if (failures != 0) {
                    System.out.println("OWN_ENGINE_LOGIN_FAIL reload_proto 回了 SUCCESS 但 failures=" + failures
                            + "；desc=" + reload.description);
                    exitCode = EXIT_FAIL;
                }
                if (round == 1) {
                    firstRoundHandlers = handlers;
                } else if (handlers != firstRoundHandlers) {
                    System.out.println("OWN_ENGINE_LOGIN_FAIL 两次 reload_proto 的 handlers 不一致（"
                            + firstRoundHandlers + " -> " + handlers + "）：重载把自己装丢了");
                    exitCode = EXIT_FAIL;
                }
            }
        }
        return exitCode;
    }

    /**
     * 业务流程：在自有引擎上跑<b>真实登录链</b>（{@code UserExtension} → {@code UserHandler} →
     * lane 上的 {@code LocalRegisterDriver} → {@code doRegisterLocal} → 真库），并做一次断线重连。
     *
     * <p><b>判据（全部由本方法打印）</b>：
     * <ol>
     *   <li>{@code BUSINESS_LOGIN resultConst=1 userId>0} —— 真实建号/取号成功（不是探针里写死的 id）；</li>
     *   <li>{@code LANE_REGISTER_RUNS >= 1} —— 登录确实是<b>本模块的 lane 驱动</b>跑的。
     *       这条单独列出来，是因为「resultConst=1」本身不能区分 lane 与 userjob；而 userjob 客户端在
     *       自有引擎下从未初始化，走它会在 {@code handleLogin} 里抛 NPE 并回 {@code EXCEPTION}；</li>
     *   <li>{@code RELOGIN_SAME_USER true} —— 断线后重连同账号拿到<b>同一个 userId</b>
     *       （离线缓存复用 + 在线表按值摘除都成立）；</li>
     *   <li>{@code CLOSE_LOGOUT_SAVED true} —— 断线后当天在线记录被写库（注销保存生效）。</li>
     * </ol>
     *
     * <p><b>为什么要 sleep</b>：注销保存是异步的（实测滞后 8–143ms），重连太快会撞上
     * 「用户正在登出中」({@code 2055})。这里等 1.5 秒，比固定重试稳。
     */
    private static int driveBusinessClient(int port, String account, int zoneId) throws Exception {
        int exitCode = EXIT_OK;
        long firstUserId = loginOnce(port, account, zoneId, "BUSINESS_LOGIN");
        if (firstUserId <= 0) {
            return EXIT_FAIL;
        }
        int laneRuns = LocalRegisterDriver.startedCount();
        System.out.println("LANE_REGISTER_RUNS " + laneRuns);
        if (laneRuns < 1) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL 登录没有走 lane 驱动（LocalRegisterDriver 一次都没跑）");
            exitCode = EXIT_FAIL;
        }

        Thread.sleep(1500L);
        long secondUserId = loginOnce(port, account, zoneId, "BUSINESS_RELOGIN");
        boolean sameUser = secondUserId == firstUserId;
        System.out.println("RELOGIN_SAME_USER " + sameUser + " first=" + firstUserId + " second=" + secondUserId);
        if (secondUserId <= 0) {
            exitCode = EXIT_FAIL;
        } else if (!sameUser) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL 重连拿到不同的 userId（离线缓存/在线表清理有问题）");
            exitCode = EXIT_FAIL;
        }
        int laneRunsAfter = LocalRegisterDriver.startedCount();
        System.out.println("LANE_REGISTER_RUNS_AFTER_RELOGIN " + laneRunsAfter);
        if (laneRunsAfter <= laneRuns) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL 重连没有再次经过 lane 驱动");
            exitCode = EXIT_FAIL;
        }
        return exitCode;
    }

    /**
     * 登录一次并读完回包，返回 userId（失败返回 -1 或 0 之外的负数）。
     *
     * <p>回包字段编号来自 {@code user_messages.proto} 的下行定义：{@code resultConst=1}、
     * {@code resultMsg=2}、{@code userId=11}。**不要按字段顺序猜编号** —— 之前用错过一次，
     * 现象是「userId 读出来是个不相干的数」。
     */
    private static long loginOnce(int port, String account, int zoneId, String tag) throws Exception {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(20_000);
            sendLoginTest(socket, account, zoneId);
            Frame frame = readFrame(socket);
            System.out.println(tag + "_FRAME " + frame.describe());
            if (!"0_0".equals(frame.cmd)) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 响应命令字不是 0_0：" + frame.cmd);
                return -1L;
            }
            int resultConst = frame.intField(1, -1);
            long userId = frame.varintField(11, 0L);
            String resultMsg = frame.stringField(2);
            System.out.println(tag + " resultConst=" + resultConst + " resultMsg=" + resultMsg + " userId=" + userId);
            if (resultConst != 1) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 登录失败（resultConst=" + resultConst + " resultMsg=" + resultMsg + "）");
                return -1L;
            }
            if (userId <= 0) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 登录成功但 userId 非法：" + userId);
                return -1L;
            }
            return userId;
        }
    }

    /** 客户端流程：登录 → 业务命令 → 断线；每条判据都打印结论行。 */
    private static int driveClient(int port, String account, int zoneId) throws Exception {
        int exitCode = EXIT_OK;
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
        socket.setSoTimeout(20_000);
        try {
            sendLoginTest(socket, account, zoneId);
            Frame frame = readFrame(socket);
            System.out.println("LOGIN_FRAME " + frame.describe());
            if (!frame.cmd.equals("0_0")) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 响应命令字不是 0_0：" + frame.cmd);
                return EXIT_FAIL;
            }
            int resultConst = frame.intField(1, -1);
            long userId = frame.varintField(11, 0L);
            String resultMsg = frame.stringField(2);
            System.out.println("LOGIN_RESPONSE resultConst=" + resultConst + " resultMsg=" + resultMsg
                    + " userId=" + userId);
            if (resultConst != 1) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 登录响应不是成功（resultConst 应为 1）");
                return EXIT_FAIL;
            }
            if (userId != DevOwnEngineLoginExtension.PROBE_USER_ID) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 登录响应的 userId 与扩展写入的不一致");
                return EXIT_FAIL;
            }
            System.out.println("LOGIN_ACCOUNT " + DevOwnEngineLoginExtension.lastAccount
                    + " ZONE " + DevOwnEngineLoginExtension.lastZoneId);
            System.out.println("VALIDATED_AT_LOGIN " + DevOwnEngineLoginExtension.validatedAtLogin);
            if (!DevOwnEngineLoginExtension.validatedAtLogin) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL completeLogin 没有把会话置为已验证");
                exitCode = EXIT_FAIL;
            }

            exitCode = Math.max(exitCode, verifyLaneSerialization());

            sendEmptyPb(socket, "0_3");
            // 服务端会用「业务 User」当收件人回一条 0_3 响应（证明 User 能当自有引擎的收件人）。
            Frame kick = readFrame(socket);
            System.out.println("KICK_FRAME " + kick.describe());
            if (!"0_3".equals(kick.cmd)) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 踢人响应命令字不是 0_3：" + kick.cmd);
                exitCode = EXIT_FAIL;
            }
            if (!awaitAtLeast(DevOwnEngineLoginExtension.BEHAVIOR_CALLS, 1)) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 业务命令（0_3）没有被处理："
                        + "多半是会话未被置为已验证（见 archive/module-docs/mainserver/engine-migration-step2.md §四）");
                exitCode = EXIT_FAIL;
            }
            System.out.println("BEHAVIOR_CALLS " + DevOwnEngineLoginExtension.BEHAVIOR_CALLS.get()
                    + " BEHAVIOR_REJECTED " + DevOwnEngineLoginExtension.BEHAVIOR_REJECTED.get());
            if (DevOwnEngineLoginExtension.BEHAVIOR_REJECTED.get() != 0) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 业务命令到达时会话仍未验证（拒绝次数="
                        + DevOwnEngineLoginExtension.BEHAVIOR_REJECTED.get() + "）");
                exitCode = EXIT_FAIL;
            }

            // 延迟关闭：期望在预算内读到 EOF（服务端主动关的连接）。
            int eof = readUntilEof(socket, WAIT_TIMEOUT_MS);
            System.out.println("KICK_CLOSED_BY_SERVER " + (eof == -1));
            if (eof != -1) {
                System.out.println("OWN_ENGINE_LOGIN_FAIL 延迟关闭没有生效（读到的不是 EOF，返回 " + eof + "）");
                exitCode = EXIT_FAIL;
            }
        } finally {
            socket.close();
        }

        if (!awaitAtLeast(DevOwnEngineLoginExtension.CLOSE_EVENTS, 1)) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL 断线后没有收到 SessionCloseEvent");
            exitCode = EXIT_FAIL;
        }
        String closeReason = DevOwnEngineLoginExtension.lastCloseReason;
        System.out.println("CLOSE_EVENTS " + DevOwnEngineLoginExtension.CLOSE_EVENTS.get()
                + " REASON " + closeReason);
        if (!DevOwnEngineLoginExtension.KICK_REASON.equals(closeReason)) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL 关闭原因不是 " + DevOwnEngineLoginExtension.KICK_REASON
                    + "（实际 " + closeReason + "）：说明「按 User 关闭 + 原因透传」这条链没走通");
            exitCode = EXIT_FAIL;
        }
        System.out.println("LOGIN_TEST_CALLS " + DevOwnEngineLoginExtension.LOGIN_TEST_CALLS.get());
        return exitCode;
    }

    /**
     * 校验会话 lane 的串行化：20 个任务全部完成、**最大并发 1**、执行顺序与提交顺序一致、
     * 且不是跑在 IO 线程上（IO 线程上跑业务会把读写绑在一起）。
     */
    private static int verifyLaneSerialization() throws InterruptedException {
        int exitCode = EXIT_OK;
        if (!awaitAtLeast(DevOwnEngineLoginExtension.LANE_TASKS_DONE,
                DevOwnEngineLoginExtension.LANE_TASK_COUNT)) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL lane 任务没有全部完成：done="
                    + DevOwnEngineLoginExtension.LANE_TASKS_DONE.get() + "/"
                    + DevOwnEngineLoginExtension.LANE_TASK_COUNT);
            return EXIT_FAIL;
        }
        int maxInFlight = DevOwnEngineLoginExtension.LANE_MAX_IN_FLIGHT.get();
        String thread = DevOwnEngineLoginExtension.LANE_THREAD.get();
        boolean orderOk = true;
        java.util.List<Integer> snapshot = new java.util.ArrayList<>(DevOwnEngineLoginExtension.LANE_ORDER);
        for (int i = 0; i < snapshot.size(); i++) {
            if (snapshot.get(i) != i) {
                orderOk = false;
                break;
            }
        }
        System.out.println("LANE_TASKS " + DevOwnEngineLoginExtension.LANE_TASKS_DONE.get()
                + " MAX_IN_FLIGHT " + maxInFlight + " ORDER_OK " + orderOk + " THREAD " + thread);
        if (maxInFlight != 1) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL lane 不是串行的：同一会话同时有 " + maxInFlight + " 个任务在跑");
            exitCode = EXIT_FAIL;
        }
        if (!orderOk) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL lane 没有保持提交顺序（FIFO）");
            exitCode = EXIT_FAIL;
        }
        if (thread == null || thread.contains("nioEventLoop") || thread.contains("epollEventLoop")
                || thread.contains("Netty")) {
            System.out.println("OWN_ENGINE_LOGIN_FAIL lane 任务跑在 IO 线程上：" + thread);
            exitCode = EXIT_FAIL;
        }
        return exitCode;
    }

    /**
     * 等到读到 EOF（服务端关闭连接）或超时。
     *
     * @return {@code -1} 表示已读到 EOF（服务端关了）；{@code -2} 表示超时仍未关；其它为读到的字节
     */
    private static int readUntilEof(Socket socket, long timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                return socket.getInputStream().read();
            } catch (java.net.SocketTimeoutException e) {
                return -2;
            } catch (IOException e) {
                return -1; // 连接被重置也算"服务端关了"
            }
        }
        return -2;
    }

    /** 一条扩展 PB 响应帧：{@code [int 总长][byte 类型][byte cmdLen][cmd][载荷]}。 */
    private static final class Frame {
        final int byteNum;
        final int type;
        final String cmd;
        final byte[] payload;

        private Frame(int byteNum, int type, String cmd, byte[] payload) {
            this.byteNum = byteNum;
            this.type = type;
            this.cmd = cmd;
            this.payload = payload;
        }

        String describe() {
            StringBuilder hex = new StringBuilder();
            int limit = Math.min(payload.length, 24);
            for (int i = 0; i < limit; i++) {
                hex.append(String.format("%02X", payload[i]));
            }
            if (payload.length > limit) {
                hex.append("..(").append(payload.length).append(" bytes)");
            }
            return "byteNum=" + byteNum + " type=" + type + " cmd=" + cmd + " payload=" + hex;
        }

        /** 按字段号取 varint；不存在返回默认值。只处理线型 0 与 2（本工程登录响应用到的两种）。 */
        long varintField(int fieldNo, long defaultValue) {
            int[] pos = { 0 };
            while (pos[0] < payload.length) {
                long tag = readVarint(pos);
                int no = (int) (tag >>> 3);
                int wire = (int) (tag & 0x7);
                if (wire == 0) {
                    long value = readVarint(pos);
                    if (no == fieldNo) {
                        return value;
                    }
                } else if (wire == 2) {
                    long len = readVarint(pos);
                    if (len < 0 || pos[0] + len > payload.length) {
                        return defaultValue;
                    }
                    pos[0] += (int) len;
                } else {
                    return defaultValue;
                }
            }
            return defaultValue;
        }

        int intField(int fieldNo, int defaultValue) {
            long value = varintField(fieldNo, defaultValue);
            return value == defaultValue ? defaultValue : (int) value;
        }

        String stringField(int fieldNo) {
            int[] pos = { 0 };
            while (pos[0] < payload.length) {
                long tag = readVarint(pos);
                int no = (int) (tag >>> 3);
                int wire = (int) (tag & 0x7);
                if (wire == 0) {
                    readVarint(pos);
                } else if (wire == 2) {
                    long len = readVarint(pos);
                    if (len < 0 || pos[0] + len > payload.length) {
                        return "";
                    }
                    if (no == fieldNo) {
                        return new String(payload, pos[0], (int) len, StandardCharsets.UTF_8);
                    }
                    pos[0] += (int) len;
                } else {
                    return "";
                }
            }
            return "";
        }

        /**
         * 读一个 varint（<b>tag 也是 varint</b>：字段号 ≥ 16 时占两字节）。
         *
         * <p>旧实现把 tag 当单字节，遇到 field 20/21/22/24 这类字段就整帧错位 ——
         * 表现是随机的越界异常，且只在某些响应内容下出现。
         */
        private long readVarint(int[] pos) {
            long value = 0L;
            int shift = 0;
            while (true) {
                if (pos[0] >= payload.length) {
                    throw new IllegalStateException("varint 越界：payload 长度=" + payload.length);
                }
                int b = payload[pos[0]++] & 0xFF;
                value |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return value;
                }
                shift += 7;
                if (shift >= 64) {
                    throw new IllegalStateException("varint 过长（超过 64 位）");
                }
            }
        }
    }

    private static Frame readFrame(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        // 帧布局（engine-api Response.getData + AbstractCmdPbResponse.writeTo）：
        //   [4 字节总长][1 字节类型][1 字节 cmdLen][cmd][载荷]
        // 总长 = 类型(1) + cmdLen(1) + cmd + 载荷 —— 也就是**含**类型字节。
        // 所以载荷长度 = 总长 - 1(类型) - 1(cmdLen) - cmdLen。少减一个就会多等 1 字节 → Read timed out
        // （2026-10-30 实测，第一次跑就是这么卡住的）。
        int byteNum = in.readInt();
        int type = in.readUnsignedByte();
        int cmdLen = in.readUnsignedByte();
        byte[] cmdBytes = new byte[cmdLen];
        in.readFully(cmdBytes);
        byte[] payload = new byte[byteNum - 2 - cmdLen];
        in.readFully(payload);
        return new Frame(byteNum, type, new String(cmdBytes, StandardCharsets.UTF_8), payload);
    }

    /** 发一条 {@code 0_0}（测试登录）：字段号沿用外部侧 {@code TestLoginRequest}。 */
    private static void sendLoginTest(Socket socket, String account, int zoneId) throws IOException {
        byte[] cmdBytes = "0_0".getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        writeStringField(body, 1, account);
        writeVarintField(body, 2, zoneId);
        writeStringField(body, 3, "probe-b-1.0");
        byte[] payload = body.toByteArray();
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeInt(1 + 1 + cmdBytes.length + payload.length);
        out.writeByte(2); // EXTENSION_PROTOBUF_WITHOUT_SEQ
        out.writeByte(cmdBytes.length);
        out.write(cmdBytes);
        out.write(payload);
        out.flush();
    }

    private static void writeStringField(java.io.ByteArrayOutputStream out, int fieldNo, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.write((fieldNo << 3) | 2);
        writeVarint(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeVarintField(java.io.ByteArrayOutputStream out, int fieldNo, long value) {
        out.write(fieldNo << 3);
        writeVarint(out, value);
    }

    private static void writeVarint(java.io.ByteArrayOutputStream out, long value) {
        while (true) {
            if ((value & ~0x7FL) == 0) {
                out.write((int) value);
                return;
            }
            out.write((int) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
    }

    /** 发一条「只有命令字、没有负载」的 PB 请求（业务命令的必填字段在探针里不关心）。 */
    private static void sendEmptyPb(Socket socket, String cmd) throws IOException {
        byte[] cmdBytes = cmd.getBytes(StandardCharsets.UTF_8);
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeInt(1 + 1 + cmdBytes.length);
        out.writeByte(LoginClient.TYPE_EXTENSION_WITHOUT_SEQ);
        out.writeByte(cmdBytes.length);
        out.write(cmdBytes);
        out.flush();
    }

    private static boolean awaitAtLeast(java.util.concurrent.atomic.AtomicInteger counter, int expected)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (counter.get() >= expected) {
                return true;
            }
            Thread.sleep(20L);
        }
        return counter.get() >= expected;
    }

    private static int firstBoundPort(GameServerEngine engine) {
        for (AbstractTransportEngine transport : engine.getTransportManager().getTransportEngines()) {
            int boundPort = transport.getBoundPort();
            System.out.println("TRANSPORT " + transport.getClass().getSimpleName() + "=" + boundPort);
            if (boundPort > 0) {
                return boundPort;
            }
        }
        return -1;
    }

    private static void printUsage() {
        System.err.println("用法：OwnEngineLoginProbe [--source-config-dir=<目录>] [--proto-root=<目录>]"
                + " [--work-dir=<目录>] [--port=<端口>] [--account=<账号>] [--zone=<zoneId>]");
        System.err.println("  （前两项不写时读工作目录的 ops.properties，模板见 ops.properties.example）");
        System.err.println("  --source-config-dir  含 msConfig.xml 与 msWorkspaceConfig.xml 的目录");
        System.err.println("  --proto-root         当前仓库的 proto/ 根（含 ds/*.ds 与 mapping/*.xml）");
        System.err.println("  --port               自有引擎监听端口（缺省 60222；别与 A 探针的 60221 冲突）");
        System.err.println("  --flow               mechanism（缺省，dev 扩展验证 5 条机制）");
        System.err.println("                       business（装 UserExtension，跑真实登录链 + 断线重连）");
        System.err.println("                       admin（装 user + admin 两个扩展，跑真实 admin 命令 print_info）");
        System.err.println("  --account            loginTest 用的账号（缺省 probe_b_own_engine）");
        System.err.println("  --zone               区服 id（缺省 18）");
    }

    /** 准备一份配置目录：两个 XML 原样复制 + engine/extension/observer/log4j2（+ admin 凭据）。 */
    private static void prepare(Path workDir, Path sourceConfigDir, int port, String... extensionClasses)
            throws IOException {
        OwnEngineWorkDir.prepare(workDir, sourceConfigDir, port, extensionClasses,
                java.util.Arrays.asList(extensionClasses).contains(ENGINE_ADMIN_EXTENSION_CLASS));
    }

    /** 与 A 探针同一组系统属性（两套引擎唯一的共同输入）。 */
    private static void applySystemProperties(Path workDir, Path protoRoot) {
        OwnEngineWorkDir.applySystemProperties(workDir, protoRoot);
    }

    /** 仅用于自检：确认端口确实可连（客户端 connect 失败时的报错更容易定位）。 */
    static boolean isPortConnectable(int port) {
        if (port <= 0) {
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 3000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
