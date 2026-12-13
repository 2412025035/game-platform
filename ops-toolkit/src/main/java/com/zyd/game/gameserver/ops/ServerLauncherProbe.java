package com.zyd.game.gameserver.ops;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import com.zyd.game.gameserver.InfrastructureBootstrap;
import com.zyd.game.gameserver.ServerLauncher;
import com.zyd.game.gameserver.admin.EngineAdminExtension;
import com.zyd.game.gameserver.config.AppConfig;
import com.zyd.game.gameserver.crossserver.CrossServerGatewayExtension;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGatewayExtension;
import com.zyd.game.gameserver.observation.PermitExpansionLogExtension;
import com.zyd.game.gameserver.peer.PeerExtension;
import com.zyd.game.gameserver.user.UserExtension;
import com.zyd.game.gameserver.user.item.ItemStoreExtension;
import com.zyd.game.gameserver.user.mail.MailboxExtension;
import com.zyd.game.gameserver.warzone.WarZoneExtension;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.gameserver.zone.placement.PlacementExtension;

/**
 * D 步探针：走<b>生产入口</b> {@link ServerLauncher#launch(String...)} 启动，
 * 再用真实客户端验证「登录 + 管理命令 + 关服」三件事。
 *
 * <p><b>与其它探针的区别</b>：{@code OwnEngineBootstrapProbe} / {@code OwnEngineLoginProbe}
 * 自己 {@code new GameServerEngine().start()}，验证的是「引擎 + 扩展能不能跑」；
 * 本探针验证的是<b>部署路径</b> —— 走生产入口之后，同一批能力还在不在。
 *
 * <p><b>判据</b>：
 * <ol>
 *   <li>{@code LAUNCHER_OWN true} —— 入口起的是自有引擎；</li>
 *   <li>{@code PORT_READY true} —— 传输起来了（引擎报的端口真的可连）；</li>
 *   <li>{@code LAUNCHER_LOGIN resultCode=1 userId>0} —— 真实登录链在<b>入口启动的引擎</b>上跑通；</li>
 *   <li>{@code LAUNCHER_ADMIN resultCode=1} —— 管理通道也在（说明两个扩展都被 yaml 装上了）；</li>
 *   <li>{@code LAUNCHER_COUNTERS seriesCountLine=true} 且 {@code maxSchedulerCount>0} ——
 *       计数器的观测出口真的通了：{@code print_info} 里有 {@code counters.seriesCount} 行，
 *       且至少一条 {@code counters.SchedulerStatus|…} 的值大于 0（全是 0 与「没接通」长得一样）；</li>
 *   <li>{@code LAUNCHER_PLACEMENT sourceLine=true statesLine=true} —— 归属观测（P0）通了：
 *       {@code placement_info} 的正文里有 {@code placement.source:} 与 {@code placement.states:}，
 *       说明命令注册了且快照真的接上了（只有 resultCode=1 证明不了后者）；</li>
 *   <li>{@code LAUNCHER_RELOAD_CONFIG resultCode=1} 且随后 {@code configReload} 的轮数增加 ——
 *       手动刷新真的落到了配置缓存上（只看 resultCode 证明不了它做了事）；</li>
 *   <li>{@code LAUNCHER_RELOAD_BROADCAST} 的正文里有 {@code broadcast=} ——
 *       没配广播时是 {@code broadcast=disabled}（此时 resultCode 必须不是 1），配了是逐台结论；
 *       这条把「广播没启用」与「命令没走到广播分支」分开；</li>
 *   <li>{@code LAUNCHER_RELOAD_BROADCAST_AGAIN} 回 {@code unchanged} 且 {@code failed=0} ——
 *       配置没再变，对端必须<b>不重读、不踢人</b>（版本比对生效的判据）；</li>
 *   <li>{@code LAUNCHER_CONFIG_HANDSHAKE_FIRST} 下发至少一族、{@code LAUNCHER_CONFIG_HANDSHAKE_SECOND}
 *       回 {@code consistent} 且不下发、{@code LAUNCHER_CONFIG_HANDSHAKE_THIRD}（上报过时版本）
 *       整族下发当前版本且 {@code entries} 非空 —— 客户端配置握手（自有 cmd {@code 90_1_0}）的三次调用，
 *       分别对应「我什么都没有」「我已拿到你刚给的版本」「我还停在旧版本」；没配玩法配置库时打
 *       {@code LAUNCHER_CONFIG_HANDSHAKE_DISABLED} 跳过；</li>
 *   <li>{@code LAUNCHER_CONFIG_VERSION resultCode=1} 且正文里有 {@code gameplayConfig=} ——
 *       玩法配置的版本查询通道通了（配了库是 {@code families=N}，没配库是 {@code disabled}，
 *       两种都是有效状态；这条判据的作用是把「没启用」与「命令没通」分开）；</li>
 *   <li>{@code LAUNCHER_RELOAD_KICK resultCode=1 kicked>=1} 且 {@code LAUNCHER_KICK_CLOSED true} ——
 *       「刷新 + 让在线玩家退出」这条链路真的把那条登录会话关掉了（玩家重连才会去拿新版本配置）；</li>
 *   <li>{@code LAUNCHER_PEER_KICK ok=true} 且逐用户行 {@code detail=<host:port>} ——
 *       跨进程踢人（{@code kick_out_user <id>} 走 {@code user.call.kickOut}）真的由对端完成，
 *       而不是本地命中；{@code LAUNCHER_PEER_KICK_OFFLINE ok=true} 表示不在线的用户回
 *       {@code USER_OFFLINE} 且结果码仍是 {@code 1}（不是失败）；</li>
 *   <li>{@code --flow=target}：只登录并等人来踢；{@code LAUNCHER_TARGET_KICK_CLOSED true} 表示
 *       服务端真的关掉了这条会话（两进程验证的目标侧判据）；</li>
 *   <li>{@code LAUNCHER_PEER_KICK_NOROUTE ok=true} —— 区号在拓扑里查不到所属单元的用户
 *       回 {@code NO_ROUTE}（结果码 {@code 17}），而不是被报成 {@code USER_OFFLINE}；</li>
 *   <li>{@code LAUNCHER_SHUTDOWN resultCode=1} + {@code PORT_CLOSED true} —— 管理命令 {@code shutdown}
 *       能让进程受控停下；</li>
 *   <li>{@code INFRA_INIT_COMPLETED >= 1} 且 {@code INFRA_DESTROY_COMPLETED >= 1} ——
 *       基础设施跟着引擎生命周期走（观察者真的被装上，且关闭时逆序回收）。</li>
 * </ol>
 *
 * <p><b>为什么用管理命令关服而不是 {@code System.exit}</b>：{@code System.exit} 会走 JVM 关闭钩子，
 * 但那样测不出「引擎自己的 shutdown 路径」；而 {@code shutdown} 是 {@code AdminMessageHandler}
 * 直接处理的命令（不经过扩展），正好同时验证「管理通道可用」与「引擎能自己停」。
 *
 * <p><b>退出路径</b>：与其它探针一致 —— try 内只记退出码，出了 try/finally 再 {@code System.exit}
 * （{@code System.exit} 不展开栈帧，写在 try 里会让 {@code finally} 不执行）。
 */
public final class ServerLauncherProbe {

    private static final String ACCOUNT = "probe_t05d_launcher";

    /** 跨进程验证用的两种角色：{@code full} = 原来的完整链路；{@code target} = 只登录并等人来踢。 */
    private static final String FLOW_FULL = "full";

    private static final String FLOW_TARGET = "target";

    private static final String ADMIN_USER = "probe_admin";

    private static final String ADMIN_PASSWORD = "probe_admin_pwd";

    private static final int EXIT_OK = 0;

    private static final int EXIT_USAGE = 2;

    private static final int EXIT_FAIL = 3;

    private static final long WAIT_TIMEOUT_MS = 30_000L;

    /** {@code --hold-seconds} 缺省：不等待，直接走关服（保持原有判据不变）。 */
    private static final int DEFAULT_HOLD_SECONDS = 0;

    private ServerLauncherProbe() {
    }

    public static void main(String[] args) throws Exception {
        Path sourceConfigDir = null;
        Path protoRoot = null;
        Path workDir = null;
        int port = 60241;
        int zoneId = 18;
        int holdSeconds = DEFAULT_HOLD_SECONDS;
        java.util.List<Path> extraProtoDirs = new java.util.ArrayList<>();
        Path handshakeDs = null;
        String flow = FLOW_FULL;
        String account = ACCOUNT;
        long kickUser = 0L;
        long kickOfflineUser = 0L;
        long kickUnroutableUser = 0L;
        for (String arg : args) {
            if (arg.startsWith("--source-config-dir=")) {
                sourceConfigDir = Paths.get(arg.substring("--source-config-dir=".length()));
            } else if (arg.startsWith("--proto-root=")) {
                protoRoot = Paths.get(arg.substring("--proto-root=".length()));
            } else if (arg.startsWith("--work-dir=")) {
                workDir = Paths.get(arg.substring("--work-dir=".length()));
            } else if (arg.startsWith("--port=")) {
                port = Integer.parseInt(arg.substring("--port=".length()).trim());
            } else if (arg.startsWith("--zone=")) {
                zoneId = Integer.parseInt(arg.substring("--zone=".length()).trim());
            } else if (arg.startsWith("--hold-seconds=")) {
                holdSeconds = Integer.parseInt(arg.substring("--hold-seconds=".length()).trim());
            } else if (arg.startsWith("--extra-proto=")) {
                // 多个自有协议面用 ';' 分隔（一个协议面一个目录，见 game-platform/proto/README.md）。
                for (String part : arg.substring("--extra-proto=".length()).split(";")) {
                    if (!part.isBlank()) {
                        extraProtoDirs.add(Paths.get(part.trim()));
                    }
                }
            } else if (arg.startsWith("--handshake-ds=")) {
                handshakeDs = Paths.get(arg.substring("--handshake-ds=".length()).trim());
            } else if (arg.startsWith("--flow=")) {
                flow = arg.substring("--flow=".length()).trim();
            } else if (arg.startsWith("--account=")) {
                account = arg.substring("--account=".length()).trim();
            } else if (arg.startsWith("--kick-user=")) {
                kickUser = Long.parseLong(arg.substring("--kick-user=".length()).trim());
            } else if (arg.startsWith("--kick-offline-user=")) {
                kickOfflineUser = Long.parseLong(arg.substring("--kick-offline-user=".length()).trim());
            } else if (arg.startsWith("--kick-unroutable-user=")) {
                kickUnroutableUser = Long.parseLong(arg.substring("--kick-unroutable-user=".length()).trim());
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
        if (workDir == null) {
            workDir = Files.createTempDirectory("own-engine-launcher");
        }

        OwnEngineWorkDir.prepare(workDir, sourceConfigDir, port,
                new String[] {UserExtension.class.getName(), EngineAdminExtension.class.getName(),
                        WarZoneExtension.class.getName(), CrossServerGatewayExtension.class.getName(),
                        CrossServerRouterGatewayExtension.class.getName(), ItemStoreExtension.class.getName(),
                        PlacementExtension.class.getName(), PermitExpansionLogExtension.class.getName(),
                        MailboxExtension.class.getName(), PeerExtension.class.getName()},
                true);
        OwnEngineWorkDir.applySystemProperties(workDir, protoRoot, extraProtoDirs);
        AppConfig.reload();


        System.out.println("CONFIG_DIR " + workDir.toAbsolutePath());
        System.out.println("TARGET_PORT " + port);

        int exitCode = EXIT_OK;
        try {
            ServerLauncher.launch();
            System.out.println("LAUNCHER_OWN true");

            if (!awaitPort(port, true)) {
                System.out.println("LAUNCHER_FAIL 引擎启动后端口仍不可连（" + port + "）；先看上方启动日志");
                exitCode = EXIT_FAIL;
            } else {
                System.out.println("PORT_READY true");
                if (FLOW_TARGET.equals(flow)) {
                    exitCode = driveTarget(port, zoneId, holdSeconds, account);
                } else {
                    exitCode = drive(port, zoneId, holdSeconds, handshakeDs, account, kickUser,
                            kickOfflineUser, kickUnroutableUser);
                }
            }
        } catch (Throwable t) {
            System.out.println("LAUNCHER_FAIL 启动或驱动抛异常：" + t);
            t.printStackTrace(System.err);
            exitCode = EXIT_FAIL;
        }

        int initCount = InfrastructureBootstrap.completedInitCount();
        int destroyCount = awaitInfraDestroy();
        System.out.println("INFRA_INIT_COMPLETED " + initCount);
        System.out.println("INFRA_INIT_FAILED " + InfrastructureBootstrap.failedInitCount());
        System.out.println("INFRA_DESTROY_COMPLETED " + destroyCount);
        if (initCount < 1) {
            System.out.println("LAUNCHER_FAIL 观察者没有被装配：基础设施一次都没初始化成功");
            exitCode = EXIT_FAIL;
        }
        if (initCount >= 1 && destroyCount < 1) {
            System.out.println("LAUNCHER_FAIL 基础设施初始化成功但关闭时没有走 destroy");
            exitCode = EXIT_FAIL;
        }
        if (exitCode == EXIT_OK) {
            System.out.println("LAUNCHER_OK");
        }
        System.exit(exitCode);
    }

    /** 登录 → （可选：保持运行若干秒，观察心跳与热更）→ 管理命令（含「刷新 + 踢人」链路）→ 关服。每条判据都打印结论行。 */
    private static int drive(int port, int zoneId, int holdSeconds, Path handshakeDs, String account,
                             long kickUser, long kickOfflineUser, long kickUnroutableUser) throws Exception {
        int exitCode = EXIT_OK;
        long userId;
        // 登录连接**保持打开**：后面那条「刷新配置 + 踢人」的判据要看服务端是否真的把它关了。
        try (Socket loginSocket = LoginClient.connect(port)) {
            LoginClient.LoginResult login = LoginClient.loginTest(loginSocket, account, zoneId);
            System.out.println("LAUNCHER_LOGIN_FRAME " + login);
            userId = login.userId;
            System.out.println("LAUNCHER_LOGIN resultConst=" + login.resultConst + " userId=" + userId);
            if (!login.success() || userId <= 0) {
                System.out.println("LAUNCHER_FAIL 登录没有成功（resultConst 应为 1、userId 应 > 0）");
                return EXIT_FAIL;
            }

            if (holdSeconds > 0 && !holdAndCheckZoneStable(zoneId, holdSeconds)) {
                exitCode = EXIT_FAIL;
            }

            try (Socket socket = LoginClient.connect(port)) {
                AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "print_info", new String[0]);
                AdminClient.Response info = AdminClient.read(socket);
                System.out.println("LAUNCHER_ADMIN_FRAME " + info.describe());
                System.out.println("LAUNCHER_ADMIN resultCode=" + info.resultCode);
                if (info.resultCode != 1) {
                    System.out.println("LAUNCHER_FAIL 管理命令没有成功（resultCode=" + info.resultCode + "）");
                    exitCode = EXIT_FAIL;
                } else if (info.description == null || !info.description.contains("userOnlineCount")) {
                    System.out.println("LAUNCHER_FAIL 管理应答正文里没有 userOnlineCount");
                    exitCode = EXIT_FAIL;
                } else {
                    // 观测出口（2026-11-23）：调度器的四个计数必须在 print_info 里真的可见。
                    // 只看「有 counters.seriesCount 行」不够 —— 全是 0 与「根本没接通」长得一样，
                    // 所以要求至少一条 SchedulerStatus 序列的值 > 0（注册/执行都会累加）。
                    long maxSchedulerCount = maxCounterValue(info.description, "counters.SchedulerStatus|");
                    boolean hasSeriesCount = info.description.contains("counters.seriesCount:");
                    System.out.println("LAUNCHER_COUNTERS seriesCountLine=" + hasSeriesCount
                            + " maxSchedulerCount=" + maxSchedulerCount);
                    if (!hasSeriesCount) {
                        System.out.println("LAUNCHER_FAIL print_info 里没有 counters.seriesCount 行："
                                + "计数没有接到观测出口");
                        exitCode = EXIT_FAIL;
                    } else if (maxSchedulerCount <= 0) {
                        System.out.println("LAUNCHER_FAIL 调度器计数全是 0：EngineCounterSink 没被调用，"
                                + "或者聚合没生效（注册阶段就应该有 SubmitTaskNum）");
                        exitCode = EXIT_FAIL;
                    }
                }

                // 归属观测（P0）：placement_info 必须能回答「哪个单元归谁、第几代、什么状态」。
                // 只看 resultCode 不够：正文里要有 source/states 行，否则命令注册了但快照没接上。
                AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "placement_info", new String[0]);
                AdminClient.Response placement = AdminClient.read(socket);
                System.out.println("LAUNCHER_PLACEMENT_FRAME " + placement.describe());
                System.out.println("LAUNCHER_PLACEMENT resultCode=" + placement.resultCode);
                String placementBody = placement.description == null ? "" : placement.description;
                System.out.println("LAUNCHER_PLACEMENT_BODY_BEGIN");
                System.out.println(placementBody);
                System.out.println("LAUNCHER_PLACEMENT_BODY_END");
                boolean placementHasSource = placementBody.contains("placement.source:");
                boolean placementHasStates = placementBody.contains("placement.states:");
                System.out.println("LAUNCHER_PLACEMENT sourceLine=" + placementHasSource
                        + " statesLine=" + placementHasStates);
                if (placement.resultCode != 1 || !placementHasSource || !placementHasStates) {
                    System.out.println("LAUNCHER_FAIL placement_info 没有成功或正文缺 source/states："
                            + "归属观测没有接到管理出口（resultCode=" + placement.resultCode + "）");
                    exitCode = EXIT_FAIL;
                }

                if (kickUser > 0 && !checkPeerKick(socket, kickUser)) {
                    exitCode = EXIT_FAIL;
                }
                if (kickOfflineUser > 0 && !checkPeerKickOffline(socket, kickOfflineUser)) {
                    exitCode = EXIT_FAIL;
                }
                if (kickUnroutableUser > 0 && !checkPeerKickNoRoute(socket, kickUnroutableUser)) {
                    exitCode = EXIT_FAIL;
                }

                // reload_config：手动刷新两张配置表（热更第一阶段）。判据是「回包里带 commonKeys=」
                // 且随后的 print_info 里 configReload 的轮数真的涨了 —— 只看 resultCode 证明不了它做了事。
                AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "reload_config", new String[0]);
                AdminClient.Response reload = AdminClient.read(socket);
                System.out.println("LAUNCHER_RELOAD_CONFIG_FRAME " + reload.describe());
                System.out.println("LAUNCHER_RELOAD_CONFIG resultCode=" + reload.resultCode);
                if (reload.resultCode != 1 || reload.description == null
                        || !reload.description.contains("commonKeys=")) {
                    System.out.println("LAUNCHER_FAIL reload_config 没有成功或正文里没有 commonKeys="
                            + "（resultCode=" + reload.resultCode + "）");
                    exitCode = EXIT_FAIL;
                } else {
                    long roundsBefore = parseRounds(info.description);
                    AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "print_info", new String[0]);
                    AdminClient.Response after = AdminClient.read(socket);
                    long roundsAfter = parseRounds(after.description);
                    System.out.println("LAUNCHER_RELOAD_ROUNDS before=" + roundsBefore + " after=" + roundsAfter);
                    if (roundsBefore < 0 || roundsAfter <= roundsBefore) {
                        System.out.println("LAUNCHER_FAIL reload_config 之后配置刷新轮数没有增加"
                                + "（before=" + roundsBefore + " after=" + roundsAfter + "）：命令没落到缓存上");
                        exitCode = EXIT_FAIL;
                    }
                }

                // reload_config broadcast：热更的跨进程那一步（本地刷新 → 扇出 → 本地踢人）。
                // 判据是正文里必须出现 broadcast= —— 两种有效状态：
                //   未配置广播 → broadcast=disabled（单服部署的常态，此时 resultCode 必须**不是** 1：
                //                运维明确要求了广播而没做成，回成功会让他以为对端也刷了）；
                //   配了广播   → broadcast=requestId=... peers=N ok=N failed=N（逐台结论）。
                // 旧实现把 broadcast 当成无关参数忽略、回 SUCCESS 且正文里没有这个键 ——
                // 所以「两者都没有」正是「命令没走到新代码」的表现。
                AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "reload_config", new String[] {"broadcast"});
                AdminClient.Response broadcast = AdminClient.read(socket);
                System.out.println("LAUNCHER_RELOAD_BROADCAST resultCode=" + broadcast.resultCode
                        + " desc=" + broadcast.description);
                String broadcastBody = broadcast.description == null ? "" : broadcast.description;
                boolean broadcastDisabled = broadcastBody.contains("broadcast=disabled");
                boolean broadcastEnabled = broadcastBody.contains("broadcast=requestId=");
                if (!broadcastDisabled && !broadcastEnabled) {
                    System.out.println("LAUNCHER_FAIL reload_config broadcast 的正文里没有 broadcast=："
                            + "这条参数没走到广播分支（正文=" + broadcastBody + "）");
                    exitCode = EXIT_FAIL;
                } else if (!broadcastBody.contains("commonKeys=")) {
                    System.out.println("LAUNCHER_FAIL reload_config broadcast 没有回本地刷新摘要："
                            + "本地都没刷上却扇出，集群会长期不一致（正文=" + broadcastBody + "）");
                    exitCode = EXIT_FAIL;
                } else if (broadcastDisabled && broadcast.resultCode == 1) {
                    System.out.println("LAUNCHER_FAIL 没配置广播却回了成功：运维会以为对端也刷新了"
                            + "（正文=" + broadcastBody + "）");
                    exitCode = EXIT_FAIL;
                } else if (broadcastEnabled && !broadcastBody.contains("peers=")) {
                    System.out.println("LAUNCHER_FAIL 广播应答里没有逐台计数 peers="
                            + "（正文=" + broadcastBody + "）");
                    exitCode = EXIT_FAIL;
                }
                if (broadcastEnabled && exitCode == EXIT_OK) {
                    // 第二次广播：本机配置没再变，对端必须回 unchanged（不重读、不踢人）。
                    // 这条把「版本比对真的生效」与「每次广播都重刷」分开 ——
                    // 后者不会报错，只会让对端每收一条通知就把全服踢一遍。
                    AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "reload_config",
                            new String[] {"broadcast"});
                    AdminClient.Response again = AdminClient.read(socket);
                    String againBody = again.description == null ? "" : again.description;
                    System.out.println("LAUNCHER_RELOAD_BROADCAST_AGAIN resultCode=" + again.resultCode
                            + " desc=" + againBody);
                    if (again.resultCode != 1 || !againBody.contains("unchanged")
                            || !againBody.contains("failed=0")) {
                        System.out.println("LAUNCHER_FAIL 第二次广播没有回 unchanged：配置没变却让对端重读"
                                + "（或对端刷新失败），正文=" + againBody);
                        exitCode = EXIT_FAIL;
                    }
                }

                // config_version：玩法配置各族的当前版本（客户端重连时按它比对）。
                // 判据只要「回包成功 + 正文里有 gameplayConfig=」：
                // 配了库时是 families=N，没配库时是 disabled —— 两种都是有效状态，
                // 而「命令没通」会表现为 resultCode≠1 或正文里没有这个键。
                AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "config_version", new String[0]);
                AdminClient.Response configVersion = AdminClient.read(socket);
                System.out.println("LAUNCHER_CONFIG_VERSION_FRAME " + configVersion.describe());
                System.out.println("LAUNCHER_CONFIG_VERSION resultCode=" + configVersion.resultCode);
                System.out.println("LAUNCHER_CONFIG_VERSION_BODY_BEGIN");
                System.out.println(configVersion.description);
                System.out.println("LAUNCHER_CONFIG_VERSION_BODY_END");
                if (configVersion.resultCode != 1) {
                    System.out.println("LAUNCHER_FAIL config_version 没有成功（resultCode=" + configVersion.resultCode
                            + " desc=" + configVersion.description + "）");
                    exitCode = EXIT_FAIL;
                } else if (configVersion.description == null || !configVersion.description.contains("gameplayConfig=")) {
                    System.out.println("LAUNCHER_FAIL config_version 的正文里没有 gameplayConfig="
                            + "（没启用与命令没通必须能分开，正文=" + configVersion.description + "）");
                    exitCode = EXIT_FAIL;
                }

                // 客户端配置握手（自有 cmd 90_1_0）：热更链路第 3 步的服务端侧。
                // 三次握手把「比对」这件事固定：
                //   ① 上报「我什么都没有」→ 服务端必须下发整族内容（否则客户端永远拿不到配置）；
                //   ② 上报 ① 拿到的版本 → 必须回 consistent 且不下发（否则每次登录都全量拉一遍）；
                //   ③ 上报一个**过时**版本 → 必须整族下发当前版本（这是热更真正的路径：发布后客户端带旧版本重连）。
                if (handshakeDs == null) {
                    System.out.println("LAUNCHER_CONFIG_HANDSHAKE_SKIPPED 没给 --handshake-ds");
                } else if (exitCode == EXIT_OK) {
                    try (Socket handshakeSocket = LoginClient.connect(port)) {
                        ConfigHandshakeClient.Result first = ConfigHandshakeClient.handshake(
                                handshakeSocket, handshakeDs, java.util.Map.of());
                        System.out.println("LAUNCHER_CONFIG_HANDSHAKE_FIRST " + first);
                        if (first.status.contains("disabled") || first.status.contains("notInitialized")) {
                            // 默认部署（没配玩法配置库）：两种状态都是有效的，只是没法验比对。
                            System.out.println("LAUNCHER_CONFIG_HANDSHAKE_DISABLED status=" + first.status);
                        } else if (first.payloadVersions.isEmpty()) {
                            System.out.println("LAUNCHER_FAIL 第一次握手没有下发任何族：客户端「什么都没有」时"
                                    + "服务端必须给全量（status=" + first.status + "）");
                            exitCode = EXIT_FAIL;
                        } else {
                            java.util.Map<String, Long> reported = new java.util.LinkedHashMap<>();
                            String family = first.payloadVersions.keySet().iterator().next();
                            reported.put(family, first.payloadVersions.get(family));
                            ConfigHandshakeClient.Result second = ConfigHandshakeClient.handshake(
                                    handshakeSocket, handshakeDs, reported);
                            System.out.println("LAUNCHER_CONFIG_HANDSHAKE_SECOND " + second
                                    + " reported=" + reported);
                            if (!second.consistentFamilies.contains(family)
                                    || !second.payloadVersions.isEmpty()) {
                                System.out.println("LAUNCHER_FAIL 第二次握手（上报已拿到的版本）应该回 consistent 且不下发，"
                                        + "实际：" + second);
                                exitCode = EXIT_FAIL;
                            }
                            if (exitCode == EXIT_OK) {
                                // ③ 上报「过时版本」→ 必须整族下发当前版本。这一条与 ② 互为反面：
                                //    只有「相同不下发、不同才下发」同时成立，热更第 3 步才算通 ——
                                //    少了它，发布新版本后客户端带旧版本重连会拿到 consistent（永远停在旧配置），
                                //    而服务端日志一切正常。
                                long serverVersion = first.payloadVersions.get(family).longValue();
                                java.util.Map<String, Long> stale = new java.util.LinkedHashMap<>();
                                stale.put(family, serverVersion > 0 ? serverVersion - 1 : serverVersion + 1);
                                ConfigHandshakeClient.Result third = ConfigHandshakeClient.handshake(
                                        handshakeSocket, handshakeDs, stale);
                                System.out.println("LAUNCHER_CONFIG_HANDSHAKE_THIRD " + third
                                        + " reported=" + stale);
                                Long sentVersion = third.payloadVersions.get(family);
                                if (sentVersion == null) {
                                    System.out.println("LAUNCHER_FAIL 第三次握手上报过时版本却没下发："
                                            + "客户端会永远停在旧配置（实际：" + third + "）");
                                    exitCode = EXIT_FAIL;
                                } else if (sentVersion.longValue() != serverVersion) {
                                    System.out.println("LAUNCHER_FAIL 下发的版本号必须是服务端当前版本 "
                                            + serverVersion + "，实际 " + sentVersion
                                            + "（把新内容标成旧版本号 = 客户端永远不再拉）");
                                    exitCode = EXIT_FAIL;
                                } else if (third.payloadEntries.getOrDefault(family,
                                        java.util.Map.of()).isEmpty()) {
                                    System.out.println("LAUNCHER_FAIL 整族下发必须是当前版本的完整内容，"
                                            + "实际 entries 为空（family=" + family + "）");
                                    exitCode = EXIT_FAIL;
                                }
                            }
                        }
                    }
                }

                // reload_config kick：热更链路的后半段 —— 先刷新、再让在线玩家退出，
                // 玩家重连时才会去拿新版本的配置。三条判据：
                //   ① 应答 resultCode=1 且正文里有 kicked=N；
                //   ② N >= 1（上面那个登录用户此刻还在线）；
                //   ③ 登录连接真的被服务端关掉（不是客户端自己断的）——
                //      只看 kicked 计数证明不了「会话被关了」，那只是个返回值。
                AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "reload_config", new String[] {"kick"});
                AdminClient.Response kicked = AdminClient.read(socket);
                System.out.println("LAUNCHER_RELOAD_KICK_FRAME " + kicked.describe());
                System.out.println("LAUNCHER_RELOAD_KICK resultCode=" + kicked.resultCode
                        + " desc=" + kicked.description);
                int kickedCount = AdminClient.parseIntValue(kicked.description, "kicked");
                System.out.println("LAUNCHER_RELOAD_KICK_COUNT kicked=" + kickedCount);
                if (kicked.resultCode != 1) {
                    System.out.println("LAUNCHER_FAIL reload_config kick 没有成功（resultCode=" + kicked.resultCode
                            + " desc=" + kicked.description + "）；刷新失败时它应该**不踢人**");
                    exitCode = EXIT_FAIL;
                } else if (kickedCount < 1) {
                    System.out.println("LAUNCHER_FAIL reload_config kick 的 kicked=" + kickedCount
                            + "：这条登录会话还在线，应该被踢掉（正文=" + kicked.description + "）");
                    exitCode = EXIT_FAIL;
                }
                boolean closedByServer = awaitRemoteClose(loginSocket, 5_000L);
                System.out.println("LAUNCHER_KICK_CLOSED " + closedByServer);
                if (kicked.resultCode == 1 && kickedCount >= 1 && !closedByServer) {
                    System.out.println("LAUNCHER_FAIL 回了 kicked=" + kickedCount
                            + " 但登录连接没被关：玩家其实没退出，重连拿不到新配置");
                    exitCode = EXIT_FAIL;
                }

                // shutdown 是引擎直接处理的命令（不经扩展）：既验证管理通道，也验证引擎能自己停。
                AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "shutdown", new String[0]);
                AdminClient.Response shutdown = AdminClient.read(socket);
                System.out.println("LAUNCHER_SHUTDOWN_FRAME " + shutdown.describe());
                System.out.println("LAUNCHER_SHUTDOWN resultCode=" + shutdown.resultCode);
                if (shutdown.resultCode != 1) {
                    System.out.println("LAUNCHER_FAIL shutdown 没有回 SUCCESS（resultCode=" + shutdown.resultCode + "）");
                    exitCode = EXIT_FAIL;
                }
            }
        }

        boolean closed = awaitPort(port, false);
        System.out.println("PORT_CLOSED " + closed);
        if (!closed) {
            System.out.println("LAUNCHER_FAIL 关服后端口仍在监听（引擎没有真正停下）");
            exitCode = EXIT_FAIL;
        }
        return exitCode;
    }

    /**
     * 等服务端把这条连接关掉（读不到更多字节、返回 EOF 或抛重置）。
     *
     * <p><b>为什么不能只等 {@code read() == -1}</b>：踢下线前服务端会先发一条「踢下线通知」帧，
     * 所以第一次读到的通常是字节而不是 EOF —— 只读一次会把它当成「没关」，
     * 于是这条判据会永远失败，而人以为是踢人没生效。
     *
     * <p><b>为什么重置也算关掉</b>：客户端没有主动关这条连接，收到 RST 只可能是服务端关的
     * （或中间设备），两种都不是「玩家还连着」。
     */
    private static boolean awaitRemoteClose(Socket socket, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            socket.setSoTimeout((int) Math.max(1L, timeoutMs));
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[512];
            while (System.currentTimeMillis() < deadline) {
                if (in.read(buffer) < 0) {
                    return true;
                }
            }
            return false;
        } catch (SocketTimeoutException e) {
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    /**
     * 从 {@code print_info} 正文里取配置缓存的轮数：{@code configReload:common[rounds=N ...]}。
     *
     * @return 取不到时返回 {@code -1}（调用方据此判失败，而不是把「没解析到」当成 0）
     */
    private static long parseRounds(String description) {
        if (description == null) {
            return -1L;
        }
        String marker = "common[rounds=";
        int index = description.indexOf(marker);
        if (index < 0) {
            return -1L;
        }
        int start = index + marker.length();
        int end = start;
        while (end < description.length() && Character.isDigit(description.charAt(end))) {
            end++;
        }
        if (end == start) {
            return -1L;
        }
        try {
            return Long.parseLong(description.substring(start, end));
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /**
     * 从 {@code print_info} 正文里取「以 {@code prefix} 开头的计数行」的最大值。
     *
     * <p>为什么取最大而不是第一条：同一前缀下每个作业类型各一行，第一条可能恰好是 0
     * （例如某个指标只在任务跑完才累加）；只要有一条 &gt; 0 就证明计数通路是活的。
     *
     * @return 没有任何匹配行时返回 {@code -1}（调用方据此判失败，而不是把「没找到」当成 0）
     */
    private static long maxCounterValue(String body, String prefix) {
        if (body == null) {
            return -1L;
        }
        long max = -1L;
        for (String line : body.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith(prefix)) {
                continue;
            }
            int colon = trimmed.lastIndexOf(':');
            if (colon < 0 || colon == trimmed.length() - 1) {
                continue;
            }
            try {
                long value = Long.parseLong(trimmed.substring(colon + 1).trim());
                if (value > max) {
                    max = value;
                }
            } catch (NumberFormatException ignored) {
                // 正文里混着别的段落时跳过这一行，不影响判据
            }
        }
        return max;
    }

    /**
     * 保持运行 {@code holdSeconds} 秒，并核对「热更没有把区服重建掉」。
     *
     * <p><b>为什么必须核对实例同一性</b>：热更每 60 秒跑一轮（{@code startReloadZoneScheduler(..., 60)}），
     * 配置没变时必须<b>保留同一个 {@code Zone} 实例</b>（见 {@code ZoneRuntimeCoordinator} 的差异计算）。
     * 写错的表现不是报错，而是区服每隔 60 秒被销毁重建一次 —— 在线用户、服级变量全丢，
     * 而日志里只有成对的 create/destroy，很容易被当成「正常的配置刷新」。
     * 这条把「是不是同一个对象」变成可断言的结论行。
     *
     * <p>同时这段等待也覆盖心跳：心跳周期按库里的配置（本环境 5000ms），
     * 期间任何一轮失败都会打 {@code <ZoneManager> heart beat error!}，在日志里直接可见。
     */
    /**
     * <b>跨进程验证的「目标进程」角色</b>：只登录、然后等人来踢。
     *
     * <h2>为什么不复用完整链路</h2>
     * 完整链路末尾要验 `reload_config kick` —— 而本角色的用户已经被别人踢掉了，
     * 那一步必然 `kicked=0`，会报一个与被测能力无关的假失败。所以目标角色到「被踢下线」为止。
     *
     * <p><b>判据</b>：登录成功并打印 {@code LAUNCHER_TARGET_READY userId=…}；
     * 在 {@code holdSeconds} 内收到服务端关闭连接 → {@code LAUNCHER_TARGET_KICK_CLOSED true}。
     */
    private static int driveTarget(int port, int zoneId, int holdSeconds, String account) throws Exception {
        try (Socket loginSocket = LoginClient.connect(port)) {
            LoginClient.LoginResult login = LoginClient.loginTest(loginSocket, account, zoneId);
            System.out.println("LAUNCHER_LOGIN_FRAME " + login);
            System.out.println("LAUNCHER_LOGIN resultConst=" + login.resultConst + " userId=" + login.userId);
            if (!login.success() || login.userId <= 0) {
                System.out.println("LAUNCHER_FAIL 目标进程登录没有成功（resultConst 应为 1、userId 应 > 0）");
                return EXIT_FAIL;
            }
            System.out.println("LAUNCHER_TARGET_READY userId=" + login.userId + " holdSeconds=" + holdSeconds);
            boolean closed = awaitRemoteClose(loginSocket, Math.max(1, holdSeconds) * 1000L);
            System.out.println("LAUNCHER_TARGET_KICK_CLOSED " + closed);
            // 与完整链路一样用管理命令关服：main 里的「基础设施 destroy 观察」只在引擎真正关闭时才成立，
            // 目标角色若直接返回，会得到一条与本片无关的假失败（8.9 的同一坑）。
            boolean shutdownOk;
            try (Socket admin = LoginClient.connect(port)) {
                AdminClient.send(admin, ADMIN_USER, ADMIN_PASSWORD, "shutdown", new String[0]);
                AdminClient.Response shutdown = AdminClient.read(admin);
                System.out.println("LAUNCHER_TARGET_SHUTDOWN_FRAME " + shutdown.describe());
                System.out.println("LAUNCHER_TARGET_SHUTDOWN resultCode=" + shutdown.resultCode);
                shutdownOk = shutdown.resultCode == 1;
            }
            if (!closed) {
                System.out.println("LAUNCHER_FAIL 目标进程在 " + holdSeconds
                        + " 秒内没有被踢下线（连接仍然开着）：跨进程投递没有到达或没有执行");
            }
            if (!shutdownOk) {
                System.out.println("LAUNCHER_FAIL 目标进程的 shutdown 没有回 SUCCESS");
            }
            return closed && shutdownOk ? EXIT_OK : EXIT_FAIL;
        }
    }

    /**
     * 跨进程踢人：本进程只发命令，目标用户应当在<b>对端</b>。
     *
     * <p><b>判据看逐用户行，而不是只看 resultCode</b>：`kicked=true` 证明真的踢了；
     * `detail=local` 说明这个用户恰好在本进程（那测的就不是跨进程）。两者必须在同一条应答里区分开。
     */
    private static boolean checkPeerKick(Socket socket, long userId) throws Exception {
        AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "kick_out_user",
                new String[] {Long.toString(userId)});
        AdminClient.Response kick = AdminClient.read(socket);
        System.out.println("LAUNCHER_PEER_KICK_FRAME " + kick.describe());
        boolean ok = kick.resultCode == 1 && kick.description != null
                && kick.description.contains("userId=" + userId)
                && kick.description.contains("kicked=true")
                && !kick.description.contains("detail=local");
        System.out.println("LAUNCHER_PEER_KICK userId=" + userId + " ok=" + ok);
        if (!ok) {
            System.out.println("LAUNCHER_FAIL 跨进程踢人没有回「对端完成」：resultCode=" + kick.resultCode
                    + " text=" + kick.description);
        }
        return ok;
    }

    /**
     * 踢一个不在任何进程的用户：必须回 {@code USER_OFFLINE}，且**不能**报成失败。
     *
     * <p>这条判据分开两件事：「所有候选都明确说不在」是正常结论（{@code offline=1 failed=0}）；
     * 「至少一台没给出结论」才是失败（{@code failed>0}，结果码 {@code 17}）。
     */
    private static boolean checkPeerKickOffline(Socket socket, long userId) throws Exception {
        AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "kick_out_user",
                new String[] {Long.toString(userId)});
        AdminClient.Response kick = AdminClient.read(socket);
        System.out.println("LAUNCHER_PEER_KICK_OFFLINE_FRAME " + kick.describe());
        boolean ok = kick.resultCode == 1 && kick.description != null
                && kick.description.contains("total=1 kicked=0 offline=1 noRoute=0 failed=0")
                && kick.description.contains("reason=" + "USER_OFFLINE");
        System.out.println("LAUNCHER_PEER_KICK_OFFLINE userId=" + userId + " ok=" + ok);
        if (!ok) {
            System.out.println("LAUNCHER_FAIL 不在线的用户必须回 USER_OFFLINE（不是失败）：resultCode="
                    + kick.resultCode + " text=" + kick.description);
        }
        return ok;
    }

    /**
     * <b>区号未登记</b>时的失败路径：查不到所属单元 → {@code UNKNOWN_LOCATION} →
     * {@code NO_ROUTE}（结果码 {@code 17}）。
     *
     * <p>这条判据把「按 id 前缀推导」证成：同一份拓扑下，已登记区号的用户能路由到节点，
     * 未登记的区号必须显式报出来（补区服配置），而不是被报成「不在线」。
     */
    private static boolean checkPeerKickNoRoute(Socket socket, long userId) throws Exception {
        AdminClient.send(socket, ADMIN_USER, ADMIN_PASSWORD, "kick_out_user",
                new String[] {Long.toString(userId)});
        AdminClient.Response kick = AdminClient.read(socket);
        System.out.println("LAUNCHER_PEER_KICK_NOROUTE_FRAME " + kick.describe());
        boolean ok = kick.resultCode == 17 && kick.description != null
                && kick.description.contains("total=1 kicked=0 offline=0 noRoute=1 failed=0")
                && kick.description.contains("reason=NO_ROUTE");
        System.out.println("LAUNCHER_PEER_KICK_NOROUTE userId=" + userId + " ok=" + ok);
        if (!ok) {
            System.out.println("LAUNCHER_FAIL 查不到位置且没有候选时必须回 NO_ROUTE（17），不能报 USER_OFFLINE："
                    + "resultCode=" + kick.resultCode + " text=" + kick.description);
        }
        return ok;
    }

    private static boolean holdAndCheckZoneStable(int zoneId, int holdSeconds) throws InterruptedException {
        Zone before = ZoneService.instance.getZone(zoneId);
        long roundsBefore = ZoneService.instance.getLoadRoundCount();
        System.out.println("ZONE_IDENTITY_BEFORE " + System.identityHashCode(before)
                + " zoneIds=" + ZoneService.instance.getZoneIdList()
                + " loadRounds=" + roundsBefore);
        for (int i = 0; i < holdSeconds; i++) {
            Thread.sleep(1000L);
        }
        Zone after = ZoneService.instance.getZone(zoneId);
        long roundsAfter = ZoneService.instance.getLoadRoundCount();
        System.out.println("ZONE_IDENTITY_AFTER " + System.identityHashCode(after)
                + " zoneIds=" + ZoneService.instance.getZoneIdList()
                + " loadRounds=" + roundsAfter);
        System.out.println("ZONE_HOLD_SECONDS " + holdSeconds);
        System.out.println("ZONE_LOAD_ROUNDS_GAINED " + (roundsAfter - roundsBefore));
        if (roundsAfter <= roundsBefore) {
            System.out.println("LAUNCHER_FAIL 保持 " + holdSeconds + " 秒期间区服热更一轮都没跑（周期 60 秒）："
                    + "配置改了不会生效，而日志里不会有任何错误");
            return false;
        }
        if (before == null || after == null) {
            System.out.println("LAUNCHER_FAIL 区服 " + zoneId + " 在保持期间不可见（before=" + before
                    + ", after=" + after + "）");
            return false;
        }
        if (before != after) {
            System.out.println("LAUNCHER_FAIL 区服 " + zoneId + " 被热更重建了：配置没变却换了实例，"
                    + "在线用户与服级变量会全部丢失");
            return false;
        }
        System.out.println("ZONE_IDENTITY_STABLE true");
        return true;
    }

    /**
     * 等基础设施销毁完成，最多 {@value #WAIT_TIMEOUT_MS} 毫秒。
     *
     * <p><b>为什么必须等</b>：关服的顺序是「传输 → 扩展 → 观察者」的<b>逆序</b>，所以
     * 「端口不可连」只是第一步；基础设施（连接池、Redis、调度）在它<b>之后</b>才回收，
     * 实测还要 2–6 秒。不等就判，会得到「初始化 1 / 销毁 0」的假失败 ——
     * 更糟的是紧接着的 {@code System.exit} 会把还在跑的回收打断，留下半关的连接池。
     */
    private static int awaitInfraDestroy() throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            int done = InfrastructureBootstrap.completedDestroyCount();
            if (done >= 1) {
                return done;
            }
            Thread.sleep(100L);
        }
        return InfrastructureBootstrap.completedDestroyCount();
    }

    /**
     * 等端口变成「可连 / 不可连」。
     *
     * <p>为什么不 sleep 固定时长：启动与关闭的耗时都随机器与库的响应变化（实测启动 3–8 秒、
     * 关闭 4–6 秒）。轮询到条件成立就返回，超时才判失败。
     */
    private static boolean awaitPort(int port, boolean expectConnectable) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (OwnEngineLoginProbe.isPortConnectable(port) == expectConnectable) {
                return true;
            }
            Thread.sleep(100L);
        }
        return OwnEngineLoginProbe.isPortConnectable(port) == expectConnectable;
    }

    private static void printUsage() {
        System.err.println("用法：ServerLauncherProbe [--source-config-dir=<目录>] [--proto-root=<目录>]"
                + " [--work-dir=<目录>] [--port=<端口>] [--zone=<zoneId>] [--hold-seconds=<秒>]");
        System.err.println("  （前两项不写时读工作目录的 ops.properties，模板见 ops.properties.example）");
        System.err.println("  --source-config-dir  含 msConfig.xml 与 msWorkspaceConfig.xml 的目录");
        System.err.println("  --proto-root         含 proto_desc_set/ 与 proto_mapping/ 的目录");
        System.err.println("  --port               自有引擎监听端口（缺省 60241）");
        System.err.println("  --zone               区服 id（缺省 18）");
        System.err.println("  --hold-seconds       登录后保持运行若干秒再关服（>60 可覆盖一轮区服热更；缺省 0）");
        System.err.println("  --extra-proto        本工程自有协议目录（含 ds/ 与 mapping/；追加到外部协议之后）。");
        System.err.println("                       多个协议面用 ';' 分隔；目录按消费方 Java 包摆，例如");
        System.err.println("                       game-platform/proto/com/zyd/game/gameserver/user 与 .../user/mail");
        System.err.println("  --handshake-ds       配置握手的描述符集（game-platform/proto/com/zyd/game/gameserver/module/activity/ds/config_handshake.ds）；"
                + "给了才会跑第 3 步判据");
        System.err.println("  --flow               full（缺省，完整链路）| target（只登录并等人来踢，用于跨进程验证）");
        System.err.println("  --account            测试登录账号（缺省 " + ACCOUNT + "；跨进程验证的两个进程必须用不同账号）");
        System.err.println("  --kick-user          登录后踢这个 userId（跨进程验证的发起方用）");
        System.err.println("  --kick-offline-user  再踢一个确定不在线的 userId，断言回 USER_OFFLINE 而不是失败");
        System.err.println("  --kick-unroutable-user  踢一个区号未登记（拓扑里查不到所属单元）的 userId：断言回 NO_ROUTE（17）");
    }
}
