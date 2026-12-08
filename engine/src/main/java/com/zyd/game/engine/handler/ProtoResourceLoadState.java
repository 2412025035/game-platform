package com.zyd.game.engine.handler;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 「本批次已加载过哪些 proto 资源」的<b>引擎实例级</b>记录，用于消除重复加载。
 *
 * <h2>它解决什么问题（P0-6，2026-12-04）</h2>
 * {@code ProtobufDescriptorPool} / {@code ProtobufMappingPool} 是<b>进程内单例</b>，而
 * {@code CmdPbMessageHandler} 的 {@code start()} / {@code reloadResource()} 每次都把整份
 * 描述符集与映射表重新读盘解析一遍。引擎默认同时启用两个 CmdPb 处理器
 * （{@code CMD_PB_WITH_SEQ} 与 {@code CMD_PB_WITHOUT_SEQ}），于是「启动一次」与
 * 「reload_proto 一次」各自都会把同一批文件解析两遍。
 * <p>
 * 这里按<b>批</b>去重：{@link MessageHandlerFactory} 在启动与每次 reload 之始调
 * {@link #beginBatch()}，处理器用 {@link #tryClaim(String)} 申请「本批次由我来加载」。
 * 同一批次里同一个 key 只有第一个申请者会拿到 {@code true}。
 *
 * <h2>为什么状态挂在引擎实例上，而不是 static</h2>
 * 同一条 JVM 会跑多个引擎（测试尤其如此），而它们的 proto 路径可以不同。
 * 进程级去重标记会让「第二个引擎换路径加载」被静默跳过 —— 那是「配了不生效」的另一种形态，
 * 而且只在多引擎/多测试时暴露。
 *
 * <h2>并发约定</h2>
 * 启动在启动线程、{@code reload_proto} 在会话的串行上下文里，两者可能并发。
 * {@link #beginBatch()} / {@link #tryClaim(String)} 用 {@link ReentrantLock} 串行化
 * （本模块禁 {@code synchronized}）。它只保护几个短操作，不包含任何 IO ——
 * 真正的读盘发生在调用方拿到 {@code true} 之后。
 */
public final class ProtoResourceLoadState {

    /** 保护 {@link #claimedKeys} 与 {@link #claimsThisBatch}。 */
    private final ReentrantLock lock = new ReentrantLock();

    /** 本批次已被申请的 key；{@link #beginBatch()} 时清空。 */
    private final Set<String> claimedKeys = new HashSet<String>();

    /** 本批次实际发生的加载次数（诊断读数，见 {@link #claimsThisBatch()}）。 */
    private int claimsThisBatch;

    /**
     * 开始一个新批次。由 {@link MessageHandlerFactory} 在<b>启动</b>与<b>每次 reload</b> 开始时调用。
     * <p>
     * 不在处理器里调：批次边界是「谁在驱动这批处理器」才知道的信息（启动 / GM 命令），
     * 让每个处理器自己猜会把边界变成「两次调用之间」，而那正是要消除的重复。
     */
    public void beginBatch() {
        lock.lock();
        try {
            claimedKeys.clear();
            claimsThisBatch = 0;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 申请「本批次由我加载这个 key」。
     *
     * @param key 资源标识（描述符集路径 + 映射表路径）
     * @return {@code true} = 本批次还没人加载过它，调用方应当真的去加载；
     *         {@code false} = 本批次已有人加载过，调用方应跳过
     */
    public boolean tryClaim(String key) {
        lock.lock();
        try {
            if (!claimedKeys.add(key)) {
                return false;
            }
            claimsThisBatch++;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 本批次实际发生的加载次数（诊断读数）。
     * <p>
     * <b>给谁用</b>：用例断言「两个 CmdPb 处理器只加载一次」（去重生效时它等于<b>不同 key 的个数</b>，
     * 而不是处理器个数）；排查「reload 到底读了几遍盘」时也可以看它。
     * <p>
     * <b>不用于业务判断</b>：它是累计计数，不是配置/状态。
     */
    public int claimsThisBatch() {
        lock.lock();
        try {
            return claimsThisBatch;
        } finally {
            lock.unlock();
        }
    }
}
