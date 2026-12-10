package com.zyd.game.gameserver.user;

/**
 * <b>「按用户串行」的投递口</b>：把一次工作交给<b>那个用户自己的 Actor</b>，而不是挤在同一条通道上。
 *
 * <p><b>为什么叫 serial 而不是 task</b>：这里承诺的是「同一个 userId 串行」，不是「跑一个任务」。
 * 本工程的「任务」指游戏内的任务系统（{@code taskPointId} / {@code onTaskPointChange}），
 * 用 task 命名会让人以为这条链路跑的是玩家任务。
 *
 * <p><b>为什么需要这个抽象</b>：投递有几种实现，但它们对调用方的语义只有一句话 ——
 * 「这次工作会在<b>这个用户</b>的串行上下文里跑，不同用户之间互不排队」：
 * <ul>
 *   <li>{@link UserActorRuntime}：自有引擎（actor 模式），<b>按 userId 分 actor</b>；</li>
 *   <li>会话 lane：引擎的 {@code SessionRequestLane}（按 sessionIdKey）—— 迁移期的可用通道。</li>
 * </ul>
 * 抽成接口是为了让「谁负责串行化」这件事只有一个判据点，而不是散在 {@code UserService} 的每个分支里。
 *
 * <p><b>返回值语义</b>：{@code true} = 已入队（<b>不保证已执行</b>）；{@code false} = 没投出去
 * （邮箱满 / runtime 已关闭 / 该实现不可用），调用方必须自己决定降级还是放弃 ——
 * 静默丢弃会让背压变成看不见的事故。
 *
 * <p><b>并发</b>：实现必须线程安全（可从任意线程提交）。
 */
interface UserSerialExecutor {

    /**
     * 投递到该用户的串行上下文（不可丢：关服时必须被消费完）。
     *
     * @param userId 用户
     * @param work   工作体；只允许在串行上下文里执行，不要阻塞等待其它用户的结果
     * @return {@code true} = 已入队；{@code false} = 没投出去
     */
    boolean submit(long userId, Runnable work);
}
