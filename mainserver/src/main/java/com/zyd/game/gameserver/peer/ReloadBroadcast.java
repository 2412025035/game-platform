package com.zyd.game.gameserver.peer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.grpc.StatusRuntimeException;

/**
 * <b>把「我刷新了配置」这件事告诉别的服</b>：星形扇出，接收方只刷新、<b>不再转发</b>。
 *
 * <h2>为什么是星形而不是链式</h2>
 * 只有发起方扇出，接收方不转发 —— 于是<b>结构上不可能成环</b>，不需要跳数计数，
 * 也不需要「谁是上游」这种状态。代价是发起方要知道全部对端，而那份清单是部署数据：
 * 来自资源库 {@code nodeconfig} 的 {@code peerHostPort}，一个节点一行（见 {@link Peers}）。
 *
 * <h2>为什么收件人不在配置文件里</h2>
 * 对端地址是部署数据，库里已经有了；再抄一份只会出现「配了但配错」——
 * 而配错的表现是「ok=0 failed=0」或「一台都没通知到」，从日志里看不出是清单写空了还是地址坏了。
 * 临时只通知某几台是运维动作，走命令参数（{@code node=<id>,<id>}），不该沉到静态配置。
 *
 * <h2>为什么带 {@code requestId}</h2>
 * 重试与运维连点都会让同一次广播被投递两次。接收方按 {@code requestId} 去重，
 * 于是重复投递只是白走一趟网络，不会把配置再刷一遍（也不会再踢一次人）。
 *
 * <h2>为什么还要带配置指纹</h2>
 * {@code requestId} 只挡得住<b>同一次</b>广播的重复投递；运维<b>分两次</b>敲命令、
 * 或者别的服已经刷过一轮，都会是新的 {@code requestId}。真正要回答的问题是
 * 「你那边的配置和我这边一样吗」—— 一样就不必重读、更不该把玩家再踢一遍。
 * 指纹由组合根 {@code EngineRuntimeExtension#configFingerprint()} 给出（真配置两段 + 玩法配置一段；内容一致 = 同一版本），
 * 接收方的比对逻辑见 {@link PeerReloadOperation}。
 *
 * <h2>为什么每台单独给结论，而不是「一台失败就整体失败」</h2>
 * 广播的失败是<b>逐台</b>的事实：三台里有一台网络不通，另外两台已经刷新了。
 * 折成一个布尔值，运维就只能整批重试 —— 而那会把已经刷新的服再刷一遍。
 *
 * <h2>为什么不重试</h2>
 * 与 {@code PeerCallClient} 同一条：调用方要知道「哪台没刷上」，自动重试会把这个事实抹掉。
 * 运维看到失败清单后决定是重发整批还是只补那几台。
 *
 * <h2>并发</h2>
 * 无状态（只持配置、调用器与地址簿），可跨线程共享。单次广播内部<b>顺序</b>调用各台：
 * 对端数量是「几台到几十台」这个量级，并发带来的复杂度（线程池、结果聚合顺序）不划算。
 */
public final class ReloadBroadcast {

    /**
     * 对端地址簿：<b>唯一来源</b>是资源库 {@code nodeconfig}（每个节点一行，字段 {@code peerHostPort}）。
     *
     * <p>抽成接口有两个原因：组合根能按<b>当前</b>拓扑取地址（拓扑热更后整份替换），
     * 用例也能不碰数据库地断言「逐台结论」「跳过本节点」。
     */
    public interface Peers {

        /** 本节点之外的<b>全部</b>节点互调地址（顺序稳定，不含本机）。 */
        List<String> all();

        /** 指定节点的互调地址；该节点没登记时为空。 */
        Optional<String> of(int nodeId);

        /** 空地址簿（单服 / 拓扑还没加载）：只接受通知，不扇出。 */
        static Peers empty() {
            return new Peers() {
                @Override
                public List<String> all() {
                    return List.of();
                }

                @Override
                public Optional<String> of(int nodeId) {
                    return Optional.empty();
                }
            };
        }
    }

    /**
     * 调一台对端。<b>失败要抛</b>（不要返回空串）—— 抛与「返回结论」在调用方那里的处置不同。
     *
     * <p>抽成接口是为了让用例能替换掉 gRPC：{@code PeerCallClient} 会真的建连接。
     */
    public interface PeerCaller {

        /**
         * @param peer    对端 {@code host:port}
         * @param context 上下文（{@code requestId} / {@code origin} / {@code kick} / 可选 {@code token}）
         * @return 对端回的人读摘要（成功时）
         * @throws Exception 没拿到结论（传输故障、对端拒绝、对端抛异常）
         */
        String call(String peer, Map<String, String> context) throws Exception;
    }

    /** 一台对端的结果。 */
    public record PeerOutcome(String peer, boolean ok, String detail) {
    }

    /** 一次扇出的汇总。 */
    public record Outcome(String requestId, List<PeerOutcome> peers) {

        public Outcome {
            peers = peers == null ? List.of() : List.copyOf(peers);
        }

        public int okCount() {
            int count = 0;
            for (PeerOutcome peer : peers) {
                if (peer.ok()) {
                    count++;
                }
            }
            return count;
        }

        public int failedCount() {
            return peers.size() - okCount();
        }

        /** 一行摘要（GM 应答用）；逐台明细见 {@link #detail()}。 */
        public String summary() {
            return "broadcast=requestId=" + requestId + " peers=" + peers.size()
                    + " ok=" + okCount() + " failed=" + failedCount();
        }

        /** 逐台明细（每台一行），失败时带原因。 */
        public String detail() {
            StringBuilder text = new StringBuilder(64 + peers.size() * 48);
            for (PeerOutcome peer : peers) {
                text.append('\n').append(peer.ok() ? "  ok   " : "  FAIL ")
                        .append(peer.peer()).append(' ').append(peer.detail());
            }
            return text.toString();
        }
    }

    /** 操作名（对端注册表的键，线上契约，不要改）。 */
    public static final String OPERATION = "reload.config";

    private final ReloadBroadcastConfig config;

    private final PeerCaller caller;

    private final Peers peers;

    /**
     * 发起方的配置指纹（{@code ConfigCaches::fingerprint}）。
     *
     * <p><b>为什么是 Supplier 而不是构造时取一次</b>：每次广播都要用<b>当前</b>指纹 ——
     * 构造发生在启动期，那时配置可能还没加载；取一次就固定在启动那一刻，
     * 表现是「对端永远认为一样」或「永远认为不一样」，两种都很难从日志看出来。
     *
     * <p>{@code null} = 不带指纹（用例与旧调用方），此时接收方一律重读。
     */
    private final java.util.function.Supplier<String> fingerprint;

    public ReloadBroadcast(ReloadBroadcastConfig config, PeerCaller caller, Peers peers) {
        this(config, caller, peers, null);
    }

    public ReloadBroadcast(ReloadBroadcastConfig config, PeerCaller caller, Peers peers,
                           java.util.function.Supplier<String> fingerprint) {
        this.config = config;
        this.caller = caller;
        this.peers = peers == null ? Peers.empty() : peers;
        this.fingerprint = fingerprint;
    }

    /**
     * 生产用的调用器：每次新建一个 gRPC 客户端、用完关闭。
     *
     * <p><b>为什么不复用长连接</b>：广播是低频运维动作（一次配置发布一次），
     * 而复用连接要回答「谁负责重连、关了怎么办」——那些答案换来的收益在这个频率上是零。
     *
     * @param config 提供 {@code deadlineMs} 与可选的 {@code token}
     */
    public static PeerCaller grpcCaller(ReloadBroadcastConfig config) {
        return (peer, context) -> {
            int colon = peer.lastIndexOf(':');
            String host = peer.substring(0, colon);
            int port = Integer.parseInt(peer.substring(colon + 1));
            try (com.zyd.game.rpc.peer.PeerCallClient client =
                         com.zyd.game.rpc.peer.PeerCallClient.connect(host, port, config.deadlineMs())) {
                com.zyd.game.rpc.peer.PeerCallReply reply =
                        client.call(OPERATION, context, new byte[0]);
                if (!reply.ok()) {
                    throw new IllegalStateException("status=" + reply.status()
                            + (reply.reason().isEmpty() ? "" : " reason=" + reply.reason())
                            + (reply.message().isEmpty() ? "" : " message=" + reply.message()));
                }
                String summary = reply.context("summary");
                return summary == null || summary.isEmpty() ? "ok" : summary;
            } catch (StatusRuntimeException e) {
                throw new IllegalStateException("transport=" + e.getStatus().getCode()
                        + (e.getStatus().getDescription() == null ? "" : " " + e.getStatus().getDescription()), e);
            }
        };
    }

    /** 地址簿里是否有可通知的对端（空 = 只收不发）。 */
    public boolean enabled() {
        return !peers.all().isEmpty();
    }

    /** 当前全部收件人地址（按拓扑实时取；日志与 GM 应答用）。 */
    public List<String> peers() {
        return peers.all();
    }

    /** 扇出给<b>全部</b>对端（{@code nodeconfig} 里除本节点外的所有节点）。 */
    public Outcome broadcast(boolean kick) {
        return broadcast(peers.all(), kick);
    }

    /**
     * 扇出给<b>指定节点</b>（GM 的 {@code node=<id>,<id>}）：地址仍从 {@code nodeconfig} 取，
     * 不认节点 id 以外的东西 —— 让「临时只通知某几台」不依赖于手工抄地址。
     *
     * <p>没登记的节点 id 折成一条失败结论（{@code nodeconfig 里没有节点 N}），
     * 而不是静默跳过：运维敲错 id 时，跳过会得到「ok=其余全成功」，看起来像发对了。
     */
    public Outcome broadcastToNodes(List<Integer> nodeIds, boolean kick) {
        List<String> targets = new ArrayList<String>(nodeIds.size());
        List<PeerOutcome> missing = new ArrayList<PeerOutcome>();
        for (Integer nodeId : nodeIds) {
            Optional<String> address = peers.of(nodeId.intValue());
            if (address.isPresent()) {
                targets.add(address.get());
            } else {
                missing.add(new PeerOutcome("node=" + nodeId, false,
                        "nodeconfig 里没有这个节点（没有可用的 peerHostPort）"));
            }
        }
        Outcome outcome = broadcast(targets, kick);
        if (missing.isEmpty()) {
            return outcome;
        }
        List<PeerOutcome> merged = new ArrayList<PeerOutcome>(outcome.peers());
        merged.addAll(missing);
        return new Outcome(outcome.requestId(), merged);
    }

    /**
     * 扇出给给定地址。
     *
     * @param kick 是否要求对端也把在线玩家踢下线（对端的刷新顺序与本地一致：先刷新、再踢）
     * @return 逐台结论
     */
    public Outcome broadcast(List<String> targets, boolean kick) {
        String requestId = UUID.randomUUID().toString();
        Map<String, String> base = new LinkedHashMap<String, String>();
        base.put("requestId", requestId);
        base.put("origin", "mainserver");
        base.put("kick", Boolean.toString(kick));
        String localFingerprint = fingerprint == null ? null : fingerprint.get();
        if (localFingerprint != null && !localFingerprint.isBlank()) {
            // 接收方拿它比对：内容一样就不重读、不踢人（见 PeerReloadOperation）。
            base.put("fingerprint", localFingerprint);
        }
        if (config.tokenRequired()) {
            base.put("token", config.token());
        }
        List<PeerOutcome> outcomes = new ArrayList<PeerOutcome>(targets.size());
        for (String peer : targets) {
            try {
                outcomes.add(new PeerOutcome(peer, true, caller.call(peer, base)));
            } catch (Exception e) {
                outcomes.add(new PeerOutcome(peer, false, describe(e)));
            }
        }
        return new Outcome(requestId, outcomes);
    }

    /** 异常折成一行（不打印堆栈：这是逐台的结论，堆栈留给日志）。 */
    private static String describe(Exception e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null || message.isEmpty() ? "" : ": " + message);
    }
}
