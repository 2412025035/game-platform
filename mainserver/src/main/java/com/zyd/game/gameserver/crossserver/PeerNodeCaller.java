package com.zyd.game.gameserver.crossserver;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;

/**
 * 按节点复用 gRPC 通道的 {@link CrossServerRouterGateway.NodeCaller}。
 *
 * <p><b>为什么按 {@code generation} 判换代</b>：同一个 {@code nodeId} 重启后地址可能变、也可能不变，
 * 但旧通道一定已经不可用。用「代次不同就重建」比「连接失败再重建」少一次必然失败的调用；
 * 而地址变化本身由节点目录携带，不需要额外探测。
 *
 * <p><b>为什么重建时加锁、调用时不加锁</b>：重建是低频写路径；把 RPC 放进锁里会让
 * 一次慢调用卡住所有节点。用「可能短暂建两/三个通道」换「调用不排队」，代价可接受（多余的会被关掉）。
 *
 * <p><b>并发</b>：{@link ConcurrentHashMap} + 重建锁；{@link PeerCallClient} 线程安全。
 */
final class PeerNodeCaller implements CrossServerRouterGateway.NodeCaller, AutoCloseable {

    private record Cached(long generation, PeerCallClient client) {
    }

    private final long deadlineMs;

    private final Map<String, Cached> clients = new ConcurrentHashMap<>();

    /** 重建通道的互斥（禁用 {@code synchronized}：仓库全局约定）。只在重建时持有，RPC 不持锁。 */
    private final java.util.concurrent.locks.ReentrantLock rebuildLock = new java.util.concurrent.locks.ReentrantLock();

    PeerNodeCaller(long deadlineMs) {
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正：" + deadlineMs);
        }
        this.deadlineMs = deadlineMs;
    }

    @Override
    public PeerCallReply call(CrossNodeInfo node, String operation, Map<String, String> context, byte[] payload) {
        Objects.requireNonNull(node, "node");
        return clientFor(node).call(operation, context, payload);
    }

    private PeerCallClient clientFor(CrossNodeInfo node) {
        Cached cached = clients.get(node.nodeId());
        if (cached != null && cached.generation() == node.generation()) {
            return cached.client();
        }
        rebuildLock.lock();
        try {
            Cached current = clients.get(node.nodeId());
            if (current != null && current.generation() == node.generation()) {
                return current.client();
            }
            PeerCallClient created = PeerCallClient.connect(node.host(), node.port(), deadlineMs);
            clients.put(node.nodeId(), new Cached(node.generation(), created));
            if (current != null) {
                current.client().close();
            }
            return created;
        } finally {
            rebuildLock.unlock();
        }
    }

    /** 当前已建立通道的节点 id（诊断）。 */
    List<String> connectedNodes() {
        return new ArrayList<>(clients.keySet());
    }

    @Override
    public void close() {
        for (Cached cached : clients.values()) {
            cached.client().close();
        }
        clients.clear();
    }
}
