package com.zyd.game.risk;

/**
 * <b>实体信号写入端口</b>：执行面（游戏服 / 登录服）把实体证据写到共享存储，决策面读取。
 *
 * <p>实现由各进程提供（基于会话 {@code RedisNode} 的覆盖写 + TTL）。
 * 写入失败只记 WARN 并计数，<b>绝不影响主流程</b>：风控是附加能力。
 */
public interface RiskSignalWriter {

    /**
     * 覆盖写一个实体的信号。
     *
     * @param signal 证据（键与值由 {@link RiskEntitySignal} 决定）
     */
    void write(RiskEntitySignal signal);

    /** 不写（默认：没有配置共享存储时）。 */
    RiskSignalWriter NONE = signal -> {
    };
}
