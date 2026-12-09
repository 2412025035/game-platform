package com.zyd.game.gm.configtable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;

/**
 * <b>切换生效并通知游戏服</b>：先在库里把生效指针切到目标快照，再逐台调 {@code reload.config}。
 *
 * <h2>为什么顺序是「先切库、再通知」</h2>
 * 游戏服收到通知后会按 {@code snapshotId} 回库取内容。先切库保证「通知到达时内容已经在了」；
 * 反过来会出现「通知先到、库还没切」——那台服就会拉不到、报错，而库里其实没问题。
 *
 * <h2>为什么逐台给结论</h2>
 * 与 {@code ReloadBroadcast} 同一条：三台里一台不通，另外两台已经换了。
 * 折成一个布尔值，运维只能整批重试，而那会把已经换过的服再换一遍（虽然同快照会被判成 unchanged）。
 *
 * <h2>为什么通知里带 {@code snapshotId} 而不是路径</h2>
 * 游戏服不需要知道 GM 的磁盘布局；{@code snapshotId} 本身就是内容哈希，天然幂等。
 *
 * <p><b>并发</b>：无共享可变状态；单次 apply 顺序调用各台（对端数量是几到几十）。
 */
@Service
@ConditionalOnProperty(name = "gm.config-tables.enabled", havingValue = "true")
public class GmConfigTableApplyService {

    /** 被通知的游戏服互调操作（线上契约）。 */
    public static final String RELOAD_OPERATION = "reload.config";

    /** 调一台对端；抽出来是为了让用例不必起 gRPC。 */
    public interface PeerCaller {
        String call(String peer, Map<String, String> context) throws Exception;
    }

    /** 一台对端的结果。 */
    public record PeerOutcome(String peer, boolean ok, String detail) {
    }

    /** 一次应用的结果。 */
    public record ApplyResult(String snapshotId, List<PeerOutcome> peers) {

        public ApplyResult {
            peers = peers == null ? List.of() : List.copyOf(peers);
        }

        public int okCount() {
            return (int) peers.stream().filter(PeerOutcome::ok).count();
        }

        public int failedCount() {
            return peers.size() - okCount();
        }
    }

    private final GmConfigTableService tables;

    private final PeerCaller caller;

    private final List<String> peers;

    private final String token;

    public GmConfigTableApplyService(
            GmConfigTableService tables,
            @Value("${gm.config-tables.apply.peers:}") String peers,
            @Value("${gm.config-tables.apply.token:}") String token,
            @Value("${gm.config-tables.apply.deadline-ms:2000}") long deadlineMs) {
        this(tables, grpcCaller(deadlineMs), parsePeers(peers), token);
    }

    /** 用例/显式构造：注入调用器。 */
    public GmConfigTableApplyService(GmConfigTableService tables, PeerCaller caller,
                                     List<String> peers, String token) {
        if (tables == null) {
            throw new IllegalArgumentException("tables 不能为 null");
        }
        if (caller == null) {
            throw new IllegalArgumentException("caller 不能为 null");
        }
        this.tables = tables;
        this.caller = caller;
        this.peers = List.copyOf(peers == null ? List.of() : peers);
        this.token = token == null ? "" : token.trim();
    }

    /**
     * 切换生效并通知全部对端。
     *
     * @param snapshotId 清单哈希
     * @return 逐台结论
     * @throws IllegalArgumentException 这个环境里没有该快照
     * @throws IllegalStateException    本进程没配快照库
     */
    public ApplyResult apply(String snapshotId) {
        if (!tables.activate(snapshotId)) {
            throw new IllegalArgumentException("环境「" + tables.env() + "」里没有快照 "
                    + snapshotId + "（先上传，或确认环境是否选对）");
        }
        String requestId = "apply:" + snapshotId + ":" + System.currentTimeMillis();
        List<PeerOutcome> outcomes = new ArrayList<>(peers.size());
        for (String peer : peers) {
            Map<String, String> context = new LinkedHashMap<>();
            context.put("requestId", requestId);
            context.put("tablesSnapshotId", snapshotId);
            if (!token.isEmpty()) {
                context.put("token", token);
            }
            try {
                outcomes.add(new PeerOutcome(peer, true, caller.call(peer, context)));
            } catch (Exception e) {
                outcomes.add(new PeerOutcome(peer, false, describe(e)));
            }
        }
        return new ApplyResult(snapshotId, outcomes);
    }

    /** 已配置的对端（日志与应答用）。 */
    public List<String> peers() {
        return peers;
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    private static List<String> parsePeers(String peers) {
        List<String> result = new ArrayList<>();
        if (peers == null) {
            return result;
        }
        for (String raw : peers.split(",")) {
            String peer = raw.trim();
            if (!peer.isEmpty()) {
                result.add(peer);
            }
        }
        return result;
    }

    /** 生产调用器：每次新建连接、用完关闭（与 GM 的其它互调客户端一致）。 */
    static PeerCaller grpcCaller(long deadlineMs) {
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("gm.config-tables.apply.deadline-ms 必须为正：" + deadlineMs);
        }
        return (peer, context) -> {
            int colon = peer.lastIndexOf(':');
            if (colon <= 0 || colon == peer.length() - 1) {
                throw new IllegalArgumentException("对端地址要写成 host:port：" + peer);
            }
            String host = peer.substring(0, colon);
            int port = Integer.parseInt(peer.substring(colon + 1));
            try (PeerCallClient client = PeerCallClient.connect(host, port, deadlineMs)) {
                PeerCallReply reply = client.call(RELOAD_OPERATION, context, new byte[0]);
                if (!reply.ok()) {
                    throw new IllegalStateException(reply.context("reason") + " " + reply.context("summary"));
                }
                String summary = reply.context("summary");
                return summary == null || summary.isBlank() ? "ok" : summary;
            }
        };
    }
}
