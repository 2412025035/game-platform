package com.zyd.game.crossserver;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.google.protobuf.ByteString;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.doudizhu.CardPattern;
import com.zyd.game.doudizhu.PlayValidator;
import com.zyd.game.gameserver.compat.PbResponseSender;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway.Route;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGatewayConfig;
import com.zyd.game.gameserver.module.match.MatchFlowService;
import com.zyd.game.gameserver.module.match.PeerMatchOperation;
import com.zyd.game.gameserver.module.room.PeerRoomPushOperation;
import com.zyd.game.gameserver.peer.PeerService;
import com.zyd.game.gameserver.peer.PeerServiceConfig;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserImpl;
import com.zyd.game.gameserver.user.UserManager;
import com.zyd.game.misc.room.plugin.GamePlugins;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.MessageBytes;
import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.MatchCancelCodec;
import com.zyd.game.rpc.match.MatchCancelReply;
import com.zyd.game.rpc.match.MatchCancelRequest;
import com.zyd.game.rpc.match.MatchJoinCodec;
import com.zyd.game.rpc.match.MatchJoinReply;
import com.zyd.game.rpc.match.MatchJoinRequest;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCommandReply;
import com.zyd.game.rpc.match.RoomEnterCodec;
import com.zyd.game.rpc.match.RoomEnterReply;
import com.zyd.game.rpc.match.RoomEnterRequest;
import com.zyd.game.rpc.match.RoomGameCommandCodec;
import com.zyd.game.rpc.match.RoomGameCommandRequest;
import com.zyd.game.rpc.match.RoomReadyCodec;
import com.zyd.game.rpc.match.RoomReadyRequest;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;

/**
 * <b>三服真多进程验收里的「一台游戏服」进程</b>（一台进程 = 一个区服 + 一个在线玩家）。
 *
 * <h2>它用到了哪些生产件</h2>
 * <ul>
 *   <li>{@link CrossServerRouterGateway#startIfConfigured}：游戏服侧多路跨服网关（控制面拉路由表、
 *       {@code NOT_OWNER} 限频刷新、绝不自动重发）；</li>
 *   <li>{@link PeerService} + {@link PeerMatchOperation} + {@link PeerRoomPushOperation}：作为互调服务端
 *       承接通道 C 的 {@code match.found} 与 {@code room.game:<cmd>} / {@code 2_*} 下行投影；</li>
 *   <li>{@link MatchFlowService}：把 {@code match.found} 变成「幂等建房 + 记绑定 + 推 2_103」；</li>
 *   <li>真实协议编解码（{@code MatchJoinCodec} / {@code RoomEnterCodec} / {@code RoomReadyCodec} /
 *       {@code RoomGameCommandCodec}）与插件规则（{@code PlayValidator} / {@code CardPattern}）。</li>
 * </ul>
 *
 * <h2>为什么不启引擎 / 为什么把 {@code 2_5/2_1/2_3/3_*} 入口抄了一遍</h2>
 * 引擎装配要整份登录/用户/配置链；本进程只验「跨服链路」这一段。{@code MatchCommandListeners} /
 * {@code RoomCommandListeners} 的跨服分支是薄薄一层「取绑定 + 编解码 + 调网关 + 推回执」，
 * 依赖会话与 {@code Zone} 单例，这里按同一口径直接调网关；{@code 2_5/2_1/2_3} 的
 * {@code 2_104} 回执、进房前绑定校验、代次取法都与监听器保持一致。
 *
 * <h2>stdin 命令 → stdout 协议行</h2>
 * 父进程用 stdin 发命令（{@code match.join} / {@code match.cancel} / {@code enter} / {@code ready} /
 * {@code auto on} / {@code route} / {@code refresh}），靠 stdout 的协议行断言：
 * <ul>
 *   <li>{@code [GameServerFlow] READY port=… zone=… user=…} —— 监听就绪；</li>
 *   <li>{@code [GameServerFlow] FRAME cmd=<cmd> user=<uid> …} —— 收到一条通道 C 推送（已按描述符解码）；</li>
 *   <li>{@code [GameServerFlow] REPLY op=… …} —— 一条 stdin 命令的执行结论；</li>
 *   <li>{@code [GameServerFlow] LOG event=… …} —— 网关结构化日志（例如
 *       {@code crossserver.router.not_owner}）；</li>
 *   <li>{@code [GameServerFlow] ERROR op=… message=…} —— 命令解析 / 本地异常。</li>
 * </ul>
 *
 * <h2>为什么帧处理与自动出牌都在单线程 worker 上</h2>
 * 通道 C 推送是在 gRPC 线程上同步进的 {@link PbResponseSender}；而房间 actor 在推完之前
 * 不会返回。若在这个线程里直接回调用游戏命令，就是「房间 actor 等我 → 我等房间 actor」的自锁
 * （只能等通道 C 的超时解开）。所以 sender 只入队，状态更新与自动出牌由 worker 串行执行。
 *
 * <p><b>并发</b>：worker 单线程拥有自动出牌状态；stdin 读线程与 gRPC 线程只向它投任务。
 */
public final class GameServerMatchFlowProbe {

    static final String READY_PREFIX = "[GameServerFlow] READY ";

    static final String LOG_PREFIX = "[GameServerFlow] LOG ";

    static final String FRAME_PREFIX = "[GameServerFlow] FRAME ";

    static final String REPLY_PREFIX = "[GameServerFlow] REPLY ";

    static final String ERROR_PREFIX = "[GameServerFlow] ERROR ";

    static final String STOPPED_LINE = "[GameServerFlow] STOPPED";

    private static final String ROOM_TYPE = "doudizhu";

    private static final String DDZ_VIEW_CLASS = "com.zyd.game.gameserver.module.doudizhu.DdzView";

    private static final String BID_CMD = "3_0";

    private static final String PLAY_CMD = "3_1";

    private static final String PASS_CMD = "3_2";

    private record Frame(String cmd, long target, Message message) {
    }

    private final int zoneId;

    private final long userId;

    private final int peerPort;

    private final Path protoDir;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "game-server-flow-probe-worker");
        thread.setDaemon(true);
        return thread;
    });

    private CrossServerRouterGateway gateway;

    private MatchFlowService flow;

    private UserImpl onlineUser;

    private PeerService peer;

    // 自动出牌状态：仅 worker 线程读写。
    private boolean auto;

    private int seat = -1;

    private List<Integer> hand = new ArrayList<>();

    private String currentRoomId = "";

    private String pendingStage;

    private List<Integer> pendingTarget = List.of();

    private GameServerMatchFlowProbe(int zoneId, long userId, int peerPort, Path protoDir) {
        this.zoneId = zoneId;
        this.userId = userId;
        this.peerPort = peerPort;
        this.protoDir = protoDir;
    }

    public static void main(String[] args) throws Exception {
        int zone = 0;
        long user = 0L;
        int peerPort = 0;
        String proto = "";
        for (String arg : args) {
            if (arg.startsWith("--zone=")) {
                zone = Integer.parseInt(arg.substring("--zone=".length()).trim());
            } else if (arg.startsWith("--user=")) {
                user = Long.parseLong(arg.substring("--user=".length()).trim());
            } else if (arg.startsWith("--peerPort=")) {
                peerPort = Integer.parseInt(arg.substring("--peerPort=".length()).trim());
            } else if (arg.startsWith("--proto=")) {
                proto = arg.substring("--proto=".length()).trim();
            } else {
                System.out.println(ERROR_PREFIX + "op=args message=unknown_" + sanitize(arg));
                System.exit(2);
                return;
            }
        }
        if (zone <= 0 || user <= 0 || peerPort <= 0 || proto.isBlank()) {
            System.out.println(ERROR_PREFIX + "op=args message=need_zone_user_peerPort_proto");
            System.exit(2);
            return;
        }
        new GameServerMatchFlowProbe(zone, user, peerPort, Path.of(proto).toAbsolutePath().normalize()).run();
    }

    private void run() throws Exception {
        loadProtocol();
        onlineUser = new UserImpl(userId);
        if (!UserManager.instance.login(onlineUser)) {
            fail("在线用户登记失败（UserManager）");
        }
        LogSink sink = (level, event, fields) -> System.out.println(
                LOG_PREFIX + "level=" + level + " event=" + event + " fields=" + fields);
        Optional<CrossServerRouterGateway> started = CrossServerRouterGateway.startIfConfigured(sink);
        if (started.isEmpty()) {
            fail("未设置 -D" + CrossServerRouterGatewayConfig.CONFIG_PATH_PROPERTY);
        }
        gateway = started.get();
        PbResponseSender sender = (cmd, message, target) -> {
            long targetUserId = target instanceof User user ? user.getId() : userId;
            worker.execute(() -> onFrame(new Frame(cmd, targetUserId, message)));
        };
        flow = new MatchFlowService(() -> MatchFlowService.adapt(gateway),
                id -> id == userId ? onlineUser : null, sender, sink);
        PeerMatchOperation.register(() -> flow);
        PeerRoomPushOperation.register(() -> sender, GamePlugins.load());
        peer = PeerService.start(new PeerServiceConfig(peerPort), sink);
        System.out.println(READY_PREFIX + "zone=" + zoneId + " user=" + userId + " port=" + peer.port()
                + " operations=" + peer.operations().size());

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String command = line.trim();
                if (command.isEmpty()) {
                    continue;
                }
                worker.execute(() -> handleCommand(command));
            }
        }
        worker.submit(this::shutdown).get(10, TimeUnit.SECONDS);
        System.exit(0);
    }

    private void loadProtocol() throws IOException {
        Path roomDir = protoDir.resolve("com/zyd/game/gameserver/module/room");
        Path ddzDir = protoDir.resolve("com/zyd/game/gameserver/module/doudizhu");
        Path roomXml = roomDir.resolve("mapping").resolve("room.xml");
        Path ddzXml = ddzDir.resolve("mapping").resolve("doudizhu.xml");
        Path roomDs = roomDir.resolve("ds").resolve("room.ds");
        Path ddzDs = ddzDir.resolve("ds").resolve("doudizhu.ds");
        for (Path file : List.of(roomXml, ddzXml, roomDs, ddzDs)) {
            if (!Files.isRegularFile(file)) {
                fail("缺少协议资源：" + file);
            }
        }
        ProtobufMappingPool.instance.loadFiles(roomXml.toString(), ddzXml.toString());
        // 描述符池一次给全（分两次调会整体替换掉前一份）。
        ProtobufDescriptorPool.instance.loadFiles(roomDs.toString(), ddzDs.toString());
    }

    // ---------------------------------------------------------------- 帧处理（worker 线程）

    private void onFrame(Frame frame) {
        String line;
        try {
            line = formatFrame(frame);
        } catch (RuntimeException e) {
            line = "cmd=" + frame.cmd() + " user=" + frame.target() + " formatError="
                    + sanitize(e.getClass().getSimpleName() + " - " + e.getMessage());
        }
        System.out.println(FRAME_PREFIX + line);
        try {
            updatePlayState(frame);
        } catch (RuntimeException e) {
            printError("frame:" + frame.cmd(), e.getClass().getSimpleName() + " - " + e.getMessage());
        }
    }

    private String formatFrame(Frame frame) {
        String cmd = frame.cmd();
        Message msg = frame.message();
        StringBuilder text = new StringBuilder("cmd=").append(cmd).append(" user=").append(frame.target());
        switch (cmd) {
            case "2_103" -> text.append(" roomId=").append(msg.getString("roomId"))
                    .append(" roomType=").append(sanitize(msg.getString("roomType")))
                    .append(" linkMode=").append(sanitize(msg.getString("linkMode")))
                    .append(" userIds=").append(joinLongs(msg.getList("userIds")))
                    .append(" route=").append(msg.getString("route"));
            case "2_104" -> text.append(" roomType=").append(sanitize(msg.getString("roomType")))
                    .append(" status=").append(sanitize(msg.getString("status")))
                    .append(" position=").append(msg.getInt("position"));
            case "2_100" -> appendRoomState(text, msg);
            case "2_101" -> text.append(" roomId=").append(msg.getString("roomId"))
                    .append(" round=").append(msg.getInt("round"))
                    .append(" winnerSeat=").append(msg.getInt("winnerSeat"))
                    .append(" summary=").append(sanitize(msg.getString("summary")))
                    .append(" deltas=").append(joinDeltas(msg.getList("scoreDeltas")));
            case "2_102" -> text.append(" roomId=").append(msg.getString("roomId"))
                    .append(" reason=").append(sanitize(msg.getString("reason")));
            case "2_200" -> text.append(" resultConst=").append(msg.getInt("resultConst"))
                    .append(" resultMsg=").append(sanitize(msg.getString("resultMsg")));
            case "3_100" -> text.append(" seat=").append(msg.getInt("seat"))
                    .append(" landlordSeat=").append(msg.getInt("landlordSeat"))
                    .append(" handCount=").append(msg.getList("hand").size())
                    .append(" hand=").append(cardsOf(msg.getList("hand")))
                    .append(" bottom=").append(cardsOf(msg.getList("bottom")));
            case "3_101" -> {
                Message target = targetOf(msg);
                text.append(" seat=").append(msg.getInt("seat"))
                        .append(" stage=").append(sanitize(msg.getString("stage")))
                        .append(" deadlineMs=").append(msg.getLong("deadlineMs"))
                        .append(" targetSeat=").append(target == null ? -1 : target.getInt("seat"))
                        .append(" targetCards=").append(cardsOf(target == null ? List.of() : target.getList("cards")))
                        .append(" targetPattern=").append(target == null ? "-" : sanitize(target.getString("pattern")));
            }
            case "3_102" -> text.append(" seat=").append(msg.getInt("seat"))
                    .append(" cards=").append(cardsOf(msg.getList("cards")))
                    .append(" pattern=").append(sanitize(msg.getString("pattern")))
                    .append(" newTrick=").append(msg.getBool("newTrick"))
                    .append(" handCounts=").append(joinHandCounts(msg.getList("players")));
            case "3_200" -> text.append(" resultConst=").append(msg.getInt("resultConst"))
                    .append(" resultMsg=").append(sanitize(msg.getString("resultMsg")));
            case "3_3" -> text.append(" resultConst=").append(msg.getInt("resultConst"))
                    .append(" cards=").append(cardsOf(msg.getList("cards")));
            default -> text.append(" payloadSize=").append(msg.getSerializedSize());
        }
        return text.toString();
    }

    private void appendRoomState(StringBuilder text, Message msg) {
        Message info = msg.getMessage("room");
        List<Message> seats = msg.getList("seats");
        StringBuilder seatText = new StringBuilder();
        for (Message seatView : seats) {
            if (seatText.length() > 0) {
                seatText.append(',');
            }
            seatText.append(seatView.getInt("index")).append(':')
                    .append(seatView.getLong("userId")).append(':')
                    .append(seatView.getString("state"));
        }
        text.append(" roomId=").append(info.getString("roomId"))
                .append(" phase=").append(info.getString("phase"))
                .append(" round=").append(info.getInt("round"))
                .append(" stateVersion=").append(info.getLong("stateVersion"))
                .append(" seats=").append(seatText.length() == 0 ? "-" : seatText);
        Object view = msg.getValue("gameView");
        byte[] viewBytes = view instanceof byte[] bytes ? bytes
                : view instanceof ByteString byteString ? byteString.toByteArray() : null;
        if (viewBytes != null && viewBytes.length > 0) {
            Message ddz = MessageBytes.decode(DDZ_VIEW_CLASS, viewBytes);
            text.append(" gameViewSeat=").append(ddz.getInt("seat"))
                    .append(" gameViewStage=").append(sanitize(ddz.getString("stage")))
                    .append(" gameViewTurnSeat=").append(ddz.getInt("turnSeat"))
                    .append(" gameViewLandlord=").append(ddz.getInt("landlordSeat"))
                    .append(" gameViewHandCount=").append(ddz.getList("hand").size());
        }
    }

    private Message targetOf(Message turn) {
        if (!turn.hasValueActually("target")) {
            return null;
        }
        Object raw = turn.getValue("target");
        return raw instanceof Message nested ? nested : null;
    }

    private void updatePlayState(Frame frame) {
        Message msg = frame.message();
        switch (frame.cmd()) {
            case "3_100" -> {
                seat = msg.getInt("seat");
                hand = new ArrayList<>(msg.getList("hand"));
            }
            case "3_102" -> {
                List<Integer> cards = msg.getList("cards");
                if (msg.getInt("seat") == seat && !cards.isEmpty()) {
                    hand.removeAll(cards);
                }
            }
            case "3_101" -> {
                String stage = msg.getString("stage");
                Message target = targetOf(msg);
                List<Integer> targetCards = target == null ? List.of() : List.copyOf(target.getList("cards"));
                if (auto) {
                    actOnTurn(stage, targetCards);
                } else {
                    pendingStage = stage;
                    pendingTarget = targetCards;
                }
            }
            case "2_103" -> currentRoomId = msg.getString("roomId");
            default -> {
            }
        }
    }

    private void actOnTurn(String stage, List<Integer> targetCards) {
        pendingStage = null;
        pendingTarget = List.of();
        if (currentRoomId.isBlank()) {
            printError("autoplay", "还没有匹配到房号（未收到 2_103）");
            return;
        }
        if ("BIDDING".equals(stage)) {
            Message request = ProtobufMessage.create(requestClass(BID_CMD))
                    .putString("roomId", currentRoomId)
                    .putInt("score", 3);
            sendGameCommand(BID_CMD, request);
            return;
        }
        CardPattern previous = null;
        if (!targetCards.isEmpty()) {
            Optional<CardPattern> parsed = CardPattern.parse(targetCards);
            if (parsed.isEmpty()) {
                printError("autoplay", "桌面牌解析失败：" + cardsOf(targetCards));
                return;
            }
            previous = parsed.get();
        }
        Optional<List<Integer>> move = PlayValidator.smallestBeating(hand, previous);
        if (move.isPresent()) {
            Message request = ProtobufMessage.create(requestClass(PLAY_CMD))
                    .putString("roomId", currentRoomId)
                    .putList("cards", move.get());
            sendGameCommand(PLAY_CMD, request);
        } else {
            Message request = ProtobufMessage.create(requestClass(PASS_CMD))
                    .putString("roomId", currentRoomId);
            sendGameCommand(PASS_CMD, request);
        }
    }

    private static String requestClass(String cmd) {
        String className = ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.REQUEST, cmd);
        if (className == null) {
            throw new IllegalStateException("命令字没有请求消息映射：" + cmd);
        }
        return className;
    }

    // ---------------------------------------------------------------- stdin 命令（worker 线程）

    private void handleCommand(String line) {
        String[] tokens = line.split("\\s+");
        String op = tokens[0];
        Map<String, String> args = new LinkedHashMap<>();
        for (int i = 1; i < tokens.length; i++) {
            int eq = tokens[i].indexOf('=');
            if (eq > 0) {
                args.put(tokens[i].substring(0, eq), tokens[i].substring(eq + 1));
            }
        }
        try {
            switch (op) {
                case "ping" -> printReply("op=ping ok=true");
                case "refresh" -> {
                    gateway.refresh();
                    printReply("op=refresh refreshes=" + gateway.refreshCount()
                            + " failed=" + gateway.failedRefreshCount());
                }
                case "route" -> printRoute();
                case "match.join" -> matchJoin(args);
                case "match.cancel" -> matchCancel(args);
                case "enter" -> enter(args);
                case "ready" -> ready(args);
                case "game" -> manualGame(args);
                case "auto" -> {
                    auto = Boolean.parseBoolean(args.getOrDefault("on", "false"));
                    printReply("op=auto on=" + auto);
                    if (auto && pendingStage != null) {
                        actOnTurn(pendingStage, pendingTarget);
                    }
                }
                default -> printError(op, "未知命令");
            }
        } catch (RuntimeException e) {
            printError(op, e.getClass().getSimpleName() + " - " + e.getMessage());
        }
    }

    private void matchJoin(Map<String, String> args) {
        String roomType = args.getOrDefault("roomType", ROOM_TYPE);
        int rating = Integer.parseInt(args.getOrDefault("rating", "0"));
        byte[] payload = new MatchJoinCodec().encodeRequest(new Object[] {new MatchJoinRequest(
                "flow:join:" + userId + ":" + System.nanoTime(), userId, zoneId, roomType, rating,
                System.currentTimeMillis())});
        PeerCallReply reply = call(MatchCalls.PURPOSE, MatchCalls.OPERATION_JOIN, payload);
        if (reply.status() != PeerStatus.OK) {
            printReply("op=match.join status=" + reply.status() + " accepted=false position=0 reason="
                    + sanitize(reply.reason()));
            return;
        }
        MatchJoinReply join = (MatchJoinReply) new MatchJoinCodec().decodeReply(reply.payload());
        if (join.accepted()) {
            flow.pushMatchAck(userId, roomType, "QUEUED", Math.max(0, join.position()));
        }
        printReply("op=match.join status=OK accepted=" + join.accepted() + " position=" + join.position()
                + " reason=" + sanitize(join.reason()));
    }

    private void matchCancel(Map<String, String> args) {
        String roomType = args.getOrDefault("roomType", ROOM_TYPE);
        int ratingBucket = Integer.parseInt(args.getOrDefault("ratingBucket", "0"));
        byte[] payload = new MatchCancelCodec().encodeRequest(new Object[] {new MatchCancelRequest(
                "flow:cancel:" + userId + ":" + System.nanoTime(), userId, roomType, ratingBucket)});
        PeerCallReply reply = call(MatchCalls.PURPOSE, MatchCalls.OPERATION_CANCEL, payload);
        if (reply.status() != PeerStatus.OK) {
            printReply("op=match.cancel status=" + reply.status() + " accepted=false reason="
                    + sanitize(reply.reason()));
            return;
        }
        MatchCancelReply cancel = (MatchCancelReply) new MatchCancelCodec().decodeReply(reply.payload());
        if (cancel.cancelled()) {
            flow.pushMatchAck(userId, roomType, "CANCELLED", 0);
        }
        printReply("op=match.cancel status=OK accepted=" + cancel.cancelled() + " reason="
                + sanitize(cancel.reason()));
    }

    private void enter(Map<String, String> args) {
        String roomId = args.getOrDefault("roomId", "");
        MatchFlowService.Binding binding = flow.bindingOf(userId).orElse(null);
        if (binding == null || !roomId.equals(binding.roomId())) {
            printReply("op=enter roomId=" + roomId + " joined=false seat=-1 resultCode=ROOM_NOT_FOUND"
                    + " epoch=0 reason=BINDING_MISMATCH");
            return;
        }
        long epoch = leaseEpoch(RoomCalls.PURPOSE);
        byte[] payload = new RoomEnterCodec().encodeRequest(new Object[] {new RoomEnterRequest(
                "flow:enter:" + userId + ":" + roomId, userId, zoneId, roomId, epoch)});
        PeerCallReply reply = call(RoomCalls.PURPOSE, RoomCalls.OPERATION_ENTER, payload);
        if (reply.status() != PeerStatus.OK) {
            printReply("op=enter roomId=" + roomId + " joined=false seat=-1 resultCode=TRANSPORT epoch="
                    + epoch + " status=" + reply.status() + " reason=" + sanitize(reply.reason()));
            return;
        }
        RoomEnterReply enter = (RoomEnterReply) new RoomEnterCodec().decodeReply(reply.payload());
        printReply("op=enter roomId=" + roomId + " joined=" + enter.joined() + " seat=" + enter.seat()
                + " resultCode=" + enter.resultCode() + " epoch=" + epoch);
    }

    private void ready(Map<String, String> args) {
        String roomId = args.getOrDefault("roomId", "");
        long epoch = leaseEpoch(RoomCalls.PURPOSE);
        byte[] payload = new RoomReadyCodec().encodeRequest(new Object[] {new RoomReadyRequest(
                "flow:ready:" + userId + ":" + roomId, roomId, userId, epoch)});
        PeerCallReply reply = call(RoomCalls.PURPOSE, RoomCalls.OPERATION_READY, payload);
        if (reply.status() != PeerStatus.OK) {
            printReply("op=ready roomId=" + roomId + " accepted=false resultCode=TRANSPORT epoch=" + epoch
                    + " status=" + reply.status() + " reason=" + sanitize(reply.reason()));
            return;
        }
        RoomCommandReply result = (RoomCommandReply) new RoomReadyCodec().decodeReply(reply.payload());
        printReply("op=ready roomId=" + roomId + " accepted=" + result.accepted() + " resultCode="
                + result.resultCode() + " epoch=" + epoch);
    }

    private void manualGame(Map<String, String> args) {
        String gameCmd = args.getOrDefault("cmd", "");
        if (gameCmd.isBlank()) {
            printError("game", "缺少 cmd=");
            return;
        }
        String className = ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.REQUEST, gameCmd);
        if (className == null) {
            printError("game", "命令字没有请求消息映射：" + gameCmd);
            return;
        }
        Message request = ProtobufMessage.create(className)
                .putString("roomId", args.getOrDefault("roomId", currentRoomId));
        if (args.containsKey("score")) {
            request.putInt("score", Integer.parseInt(args.get("score")));
        }
        if (args.containsKey("cards")) {
            request.putList("cards", parseInts(args.get("cards")));
        }
        sendGameCommand(gameCmd, request);
    }

    private void sendGameCommand(String gameCmd, Message request) {
        long epoch = leaseEpoch(RoomCalls.PURPOSE);
        byte[] body = MessageBytes.tryEncode(request).orElse(null);
        if (body == null) {
            printError("game:" + gameCmd, "请求消息不可序列化");
            return;
        }
        RoomGameCommandRequest commandRequest = new RoomGameCommandRequest(
                "flow:game:" + userId + ":" + gameCmd + ":" + System.nanoTime(), userId, currentRoomId,
                gameCmd, body, epoch);
        PeerCallReply reply = call(RoomCalls.PURPOSE, RoomCalls.OPERATION_GAME_COMMAND,
                new RoomGameCommandCodec().encodeRequest(new Object[] {commandRequest}));
        if (reply.status() != PeerStatus.OK) {
            printReply("op=game cmd=" + gameCmd + " status=" + reply.status() + " accepted=false resultCode=TRANSPORT"
                    + " epoch=" + epoch + " reason=" + sanitize(reply.reason()));
            return;
        }
        RoomCommandReply result = (RoomCommandReply) new RoomGameCommandCodec().decodeReply(reply.payload());
        printReply("op=game cmd=" + gameCmd + " status=OK accepted=" + result.accepted() + " resultCode="
                + result.resultCode() + " epoch=" + epoch);
    }

    private void printRoute() {
        for (String purpose : List.of(RoomCalls.PURPOSE, MatchCalls.PURPOSE)) {
            Route route = gateway.route(purpose, zoneId).orElse(null);
            if (route == null) {
                printReply("op=route purpose=" + purpose + " owner=- epoch=0 group=- snapshot=0");
            } else {
                printReply("op=route purpose=" + purpose + " owner=" + route.ownerNodeId()
                        + " epoch=" + route.ownerEpoch() + " group=" + route.groupIndex()
                        + " snapshot=" + route.snapshotVersion());
            }
        }
    }

    private long leaseEpoch(String purpose) {
        return gateway.route(purpose, zoneId).map(Route::ownerEpoch).orElse(0L);
    }

    private PeerCallReply call(String purpose, String operation, byte[] payload) {
        try {
            return gateway.call(purpose, zoneId, operation, payload);
        } catch (RuntimeException e) {
            return new PeerCallReply(PeerStatus.FAILED, "TRANSPORT", new byte[0],
                    e.getClass().getSimpleName() + " - " + e.getMessage(), Map.of());
        }
    }

    private void shutdown() {
        if (peer != null) {
            try {
                peer.close();
            } catch (RuntimeException ignored) {
                // 关闭路径不掩盖主流程结果
            }
        }
        if (gateway != null) {
            try {
                gateway.close();
            } catch (RuntimeException ignored) {
                // 同上
            }
        }
        System.out.println(STOPPED_LINE);
    }

    // ---------------------------------------------------------------- 格式工具

    private void printReply(String text) {
        System.out.println(REPLY_PREFIX + text);
    }

    private void printError(String op, String message) {
        System.out.println(ERROR_PREFIX + "op=" + sanitize(op) + " message=" + sanitize(message));
    }

    private static void fail(String message) {
        System.out.println(ERROR_PREFIX + "op=startup message=" + sanitize(message));
        System.exit(4);
    }

    private static String sanitize(Object value) {
        if (value == null) {
            return "-";
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return "-";
        }
        return text.replaceAll("\\s+", "_");
    }

    private static String cardsOf(List<Integer> cards) {
        if (cards == null || cards.isEmpty()) {
            return "-";
        }
        StringBuilder text = new StringBuilder();
        for (Integer card : cards) {
            if (text.length() > 0) {
                text.append(',');
            }
            text.append(card);
        }
        return text.toString();
    }

    private static String joinLongs(List<Long> values) {
        if (values == null || values.isEmpty()) {
            return "-";
        }
        StringBuilder text = new StringBuilder();
        for (Long value : values) {
            if (text.length() > 0) {
                text.append(',');
            }
            text.append(value);
        }
        return text.toString();
    }

    private static String joinDeltas(List<Message> deltas) {
        if (deltas == null || deltas.isEmpty()) {
            return "-";
        }
        StringBuilder text = new StringBuilder();
        for (Message delta : deltas) {
            if (text.length() > 0) {
                text.append(',');
            }
            text.append(delta.getInt("seat")).append(':').append(delta.getLong("delta"));
        }
        return text.toString();
    }

    private static String joinHandCounts(List<Message> players) {
        if (players == null || players.isEmpty()) {
            return "-";
        }
        StringBuilder text = new StringBuilder();
        for (Message player : players) {
            if (text.length() > 0) {
                text.append(',');
            }
            text.append(player.getInt("seat")).append(':').append(player.getInt("handCount"));
        }
        return text.toString();
    }

    private static List<Integer> parseInts(String raw) {
        List<Integer> result = new ArrayList<>();
        for (String token : raw.split(",")) {
            String value = token.trim();
            if (!value.isEmpty()) {
                result.add(Integer.valueOf(value));
            }
        }
        return result;
    }
}
