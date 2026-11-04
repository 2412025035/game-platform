package com.zyd.game.engine.session;

/**
 * 空闲判定所需的最小会话视图（接口隔离）。
 * <p>
 * <b>为什么不让 {@link SessionIdlePolicy} 直接吃 {@link SessionImpl}</b>：判定只用到 5 个读数，
 * 而构造一个真实的 {@code SessionImpl} 需要 Netty {@code Channel}
 * （见 {@code TCPSessionImpl}）—— 那会把一个纯时间戳判定绑上网络设施，
 * 结果只能靠起一台服务器来验证。
 * 抽成最小接口后，用例用十几行的假实现就能覆盖"验证超时 / 空闲踢出 / 空闲事件补发"整张判定表。
 * <p>
 * 实现者：{@link SessionImpl}（生产）与用例里的假实现。
 * <p>
 * 线程约定：{@link #setLatestIdleTriggerTimeNS(long)} 是读改写（"上次投递到哪"），
 * 调用方必须保证同一会话的 {@link SessionIdlePolicy#evaluate} 在串行上下文中执行
 * （当前是 {@link SessionScheduler#THREAD_NAME} 单线程）。
 */
interface SessionIdleView {

    /**
     * 会话是否已通过验证（PingPong/Admin 通过后置位）。
     */
    boolean isValidated();

    /**
     * 会话注册时间（{@code System.nanoTime()}），用于"未验证超时"判定。
     */
    long getRegisterTimeNS();

    /**
     * 最近一次收到请求的时间（{@code System.nanoTime()}）。
     * <p>
     * 由 Netty IO 线程写、本判定的调度线程读，实现必须保证可见性（见 {@code SessionImpl} 的字段注释）。
     */
    long getLatestRqstTimeNS();

    /**
     * 空闲事件锚点：上次投递到的时间点；{@code <= 0} 表示本会话还没进入过空闲区间。
     */
    long getLatestIdleTriggerTimeNS();

    /**
     * 推进空闲事件锚点。语义是"把欠账一次结清"，不是"加一条事件"。
     */
    void setLatestIdleTriggerTimeNS(long latestIdleTriggerTimeNS);
}
