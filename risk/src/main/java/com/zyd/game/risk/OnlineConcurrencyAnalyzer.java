package com.zyd.game.risk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * <b>在线并发分析（纯计算）</b>：给定「在线玩家 → 客户端 IP」，找出同 IP 下挂了多个号的玩家。
 *
 * <h2>为什么要这个特征</h2>
 * 工作室/脚本通常一台机器（或同一出口 IP）同时挂多个号。单个号的行为可能很像人，
 * 但「同一个 IP 上同时在线 N 个号」是一个号自己伪造不出来的旁证。
 *
 * <h2>为什么只是特征，不是判定</h2>
 * 网吧、家庭共享路由、运营商 NAT 都会让正常玩家同 IP。所以这里只产出「同 IP 在线号数」，
 * 交给风控服务与其它信号一起算分；<b>本类不做任何处置</b>。
 *
 * <h2>为什么排除空 IP</h2>
 * 取不到 IP 的会话（代理、断线中）不能被当成「同一个 IP」，否则它们会互相牵连。
 *
 * <p><b>并发</b>：无状态，纯函数。
 */
public final class OnlineConcurrencyAnalyzer {

    private OnlineConcurrencyAnalyzer() {
    }

    /**
     * 一个玩家同 IP 的在线情况。
     *
     * @param userId 玩家 id
     * @param ip     客户端 IP（非空）
     * @param peers  同 IP 同时在线的号数（含自己，>= 1）
     */
    public record Peer(long userId, String ip, int peers) {
    }

    /**
     * 计算每个玩家的同 IP 在线号数。
     *
     * @param onlineUserIdToIp 在线玩家 → IP（可含空值条目，会被排除）
     * @return 按 (号数降序, 玩家 id 升序) 排列的结果；只含有效 IP 的玩家
     */
    public static List<Peer> analyze(Map<Long, String> onlineUserIdToIp) {
        if (onlineUserIdToIp == null || onlineUserIdToIp.isEmpty()) {
            return List.of();
        }
        Map<String, Integer> countByIp = new HashMap<>();
        onlineUserIdToIp.forEach((userId, ip) -> {
            if (userId != null && userId > 0 && valid(ip)) {
                countByIp.merge(ip, 1, Integer::sum);
            }
        });
        List<Peer> peers = new ArrayList<>(onlineUserIdToIp.size());
        onlineUserIdToIp.forEach((userId, ip) -> {
            if (userId != null && userId > 0 && valid(ip)) {
                peers.add(new Peer(userId, ip, countByIp.getOrDefault(ip, 1)));
            }
        });        peers.sort(Comparator.comparingInt(Peer::peers).reversed()
                .thenComparingLong(Peer::userId));
        return peers;
    }

    /** 只要「多于一个号」的那些（分析入口真正关心的子集）。 */
    public static List<Peer> shared(List<Peer> peers) {
        if (peers == null || peers.isEmpty()) {
            return List.of();
        }
        return peers.stream().filter(peer -> peer.peers() > 1).toList();
    }

    private static boolean valid(String ip) {
        return ip != null && !ip.isBlank() && !Objects.equals(ip.trim(), "0.0.0.0");
    }
}
