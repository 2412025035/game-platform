package com.zyd.game.gameserver.scheduler;

/**
 * <b>带分片键的一次提交</b>：把调用方给的分片键与任务包在一起，交给分片调度器。
 *
 * <p>分片调度器按 {@link #getShardingKey()} 把任务送到固定的执行队列，
 * 从而让「同一个键的任务」保持顺序 —— 这是它存在的唯一理由，
 * 不要为了省一层包装而把裸 {@link Runnable} 直接投进去。
 */
class ShardingRunnable implements Runnable {

    private final int shardingKey;
    private final Runnable runnable;

    ShardingRunnable(int shardingKey, Runnable runnable) {
        this.shardingKey = shardingKey;
        this.runnable = runnable;
    }

    public int getShardingKey() {
        return shardingKey;
    }

    @Override
    public void run() {
        runnable.run();
    }

}
