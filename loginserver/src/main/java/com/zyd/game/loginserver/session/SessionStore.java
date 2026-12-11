package com.zyd.game.loginserver.session;

import java.util.Optional;

/**
 * 会话凭证的<b>服务端存储</b>：签发的 token 与它代表的用户事实。
 *
 * <p><b>为什么是接口</b>：生产实现在 Redis（{@link RedisSessionStore}），测试要能在不起 Redis 时
 * 断言「签发 → 查询 → 撤销」的语义。接口只表达三件事，不暴露连接或键名。
 *
 * <p><b>失败语义</b>：存储不可达时<b>抛</b>运行时异常，不返回「空」假装没登录过 ——
 * 调用方（登录链路）必须能把「没这个会话」与「存储挂了」分开处理。
 *
 * <p><b>并发</b>：实现必须线程安全；{@link #issue} 的撤销 + 写入要保证同一用户同一时刻只有一个有效会话。
 */
public interface SessionStore {

    /**
     * 签发一个新会话；<b>同一用户已有的会话会立即失效</b>（防会话固定与多端并存）。
     *
     * @param record 会话事实
     * @return 新 token（不透明、URL 安全）
     */
    String issue(SessionRecord record);

    /**
     * 按 token 查会话。
     *
     * @return 存在且未过期时返回事实；不存在 / 已过期 / 已撤销返回空
     */
    Optional<SessionRecord> find(String token);

    /**
     * 撤销 token（登出、封号、改密、踢人）。
     *
     * @return 确实存在并被删除时为 true
     */
    boolean revoke(String token);
}
