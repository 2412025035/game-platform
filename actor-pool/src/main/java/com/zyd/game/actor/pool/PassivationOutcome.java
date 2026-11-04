package com.zyd.game.actor.pool;

/**
 * {@link ManagedActor#onPassivate()} 的返回结果。我把它做成枚举而不是布尔：第三个状态（"再等等"）迟早要用。
 */
public enum PassivationOutcome {
    /**
     * 允许回收。我把它设成默认：状态处理完了，或者本来就允许丢。
     * <p>
     * 框架随后会尝试最终摘除；若期间又有新消息到达，摘除会被取消（actor 继续存活）。
     */
    DESTROY,
    /**
     * 暂不回收（例如落库失败）。我让框架保留 actor 并按退避重试，而不是直接销毁丢状态。
     * <p>
     * 框架保留该 actor，按退避间隔后重新发起一次 passivation，不会被强制销毁。
     */
    RETRY_LATER
}