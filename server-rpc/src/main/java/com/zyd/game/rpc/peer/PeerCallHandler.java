package com.zyd.game.rpc.peer;

/**
 * 一次互调请求的处理器：<b>一个操作名一个实现</b>。
 *
 * <p><b>为什么是函数式接口</b>：一个操作就是「拿到上下文 → 干活 → 返回负载」。业务侧注册
 * {@code operation -> handler} 即可，不需要继承基类，也不需要认识 gRPC。
 *
 * <p><b>拒绝要用 {@link PeerCallRejectedException}</b>：它带一个<b>机器可读的原因码</b>
 * （例如 {@code VERSION_MISMATCH} / {@code NO_ROUTE}），调用方据此决定动作。
 * 抛其它异常会被折成 {@code FAILED}（消息里带类型与原因，不带堆栈 —— 堆栈留在服务端日志）。
 *
 * <p><b>并发</b>：处理器会被不同会话的 lane 并发调用，实现必须线程安全。
 */
@FunctionalInterface
public interface PeerCallHandler {

    /**
     * 执行一次操作。
     *
     * @param call 操作名 + 上下文 + 负载
     * @return 负载与回填元信息；不要返回 {@code null}（返回 {@link PeerResult#of} 的空结果）
     * @throws PeerCallRejectedException 业务拒绝（带原因码）
     * @throws Exception                 其它失败（会被折成 {@code FAILED}）
     */
    PeerResult handle(PeerCall call) throws Exception;
}
