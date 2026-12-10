package com.zyd.game.gm.peer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;

/**
 * <b>GM 向游戏服发起互调的最小公用件</b>：解析对端列表、建连接、调一个操作、收摘要。
 *
 * <h2>为什么抽出来</h2>
 * 「内容表切换生效」与「运营参数一键发布」都要做同一件事：按配置的 {@code host:port} 逐台调
 * {@code reload.config}，把每台的结论原样带回去。两处各写一遍的代价不是重复，
 * 而是<b>两处对「地址写错 / 超时 / 对端拒绝」的处理会漂移</b> —— 一处把拒绝当失败、
 * 另一处当成功，运维看到的两张表就对不上。
 *
 * <h2>为什么不在这里做扇出循环</h2>
 * 两类调用的上下文不同（内容表带 {@code tablesSnapshotId}，参数带 {@code params=true}），
 * 而「逐台结论」的落点也不同（各自的 record）。这里只提供
 * {@link #reloadCaller(long)} 与 {@link #parsePeers(String)}，循环留在调用方。
 *
 * <p><b>并发</b>：{@link #reloadCaller(long)} 返回的调用器无状态（每次新建连接、用完关闭），
 * 可并发使用。
 */
public final class GmPeerCalls {

    /** 游戏服的配置刷新操作（线上契约；入站实现在 {@code gameserver.peer.PeerReloadOperation}）。 */
    public static final String RELOAD_CONFIG = "reload.config";

    private GmPeerCalls() {
    }

    /** 调一台对端；抽成接口是为了让用例不必起 gRPC。 */
    public interface Caller {

        String call(String peer, Map<String, String> context) throws Exception;
    }

    /** 一台对端的结果。 */
    public record PeerOutcome(String peer, boolean ok, String detail) {
    }

    /**
     * 解析对端列表。
     *
     * @param peers {@code host:port} 逗号分隔；{@code null} / 空白 = 没有对端
     * @return 去空白、去空项后的列表（保持配置顺序）
     */
    public static List<String> parsePeers(String peers) {
        List<String> result = new ArrayList<String>();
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

    /**
     * 生产调用器：每次新建连接、用完关闭（与 GM 的其它互调客户端一致）。
     *
     * <p><b>为什么每次新建</b>：GM 的发布是低频人工动作（一天几次），常驻连接池换不到什么，
     * 却会多出一个「对端重启后连接失效」的状态要维护。
     *
     * @param deadlineMs 单台超时（毫秒），必须为正
     * @return 调用器；对端返回 {@code ok=false} 时抛 {@link IllegalStateException}（由调用方折成结论）
     */
    public static Caller reloadCaller(long deadlineMs) {
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("单台超时必须为正（毫秒），实际 " + deadlineMs);
        }
        return (peer, context) -> {
            int colon = peer.lastIndexOf(':');
            if (colon <= 0 || colon == peer.length() - 1) {
                throw new IllegalArgumentException("对端地址要写成 host:port：" + peer);
            }
            String host = peer.substring(0, colon);
            int port = Integer.parseInt(peer.substring(colon + 1));
            try (PeerCallClient client = PeerCallClient.connect(host, port, deadlineMs)) {
                PeerCallReply reply = client.call(RELOAD_CONFIG, context, new byte[0]);
                if (!reply.ok()) {
                    throw new IllegalStateException(reply.context("reason") + " " + reply.context("summary"));
                }
                String summary = reply.context("summary");
                return summary == null || summary.isBlank() ? "ok" : summary;
            }
        };
    }
}
