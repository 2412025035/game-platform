package com.zyd.game.redis;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * <b>跨进程</b>锁：用 Redis 的 {@code INCR} + {@code EXPIRE} 抢一个键。
 *
 * <p><b>定位</b>：防的是<b>多个进程</b>同时做同一件事（例如两个服同时跑一次结算）。
 * 它<b>不</b>防同进程内的并发 —— 那要用本进程自己的锁（{@code ReentrantLock}），
 * 两者互不替代：本类允许同一进程的不同线程先后抢到同一个键。
 *
 * <p><b>失败语义（刻意如此）</b>：{@link #tryLock()} 在 Redis 不可达 / 超时 / 键已被占 时
 * 一律返回 {@code false}，不抛异常。理由是调用方拿到 false 的处置与「没抢到」相同
 * （跳过本轮），抛异常会逼每个调用点写一遍 try/catch。代价是<b>Redis 故障与「别人先抢到」看起来一样</b>，
 * 所以失败原因记 DEBUG（含异常），排查时把日志级别调到 DEBUG 就能区分。
 *
 * <p><b>已知边界</b>：{@code INCR} 与 {@code EXPIRE} 是两条命令，中间进程崩溃会留下<b>不过期</b>的键
 * —— 下一次抢锁会一直失败（值 > 1）。要根治得用 Lua 原子脚本；现有调用点没有用到这把锁
 * （2026-11-19 实测 {@code game-platform} 内零调用），先保持与替换前一致的行为，别在这里悄悄改语义。
 */
public class RedisLock {

    private static final Logger LOG = LoggerFactory.getLogger(RedisLock.class);

    private final RedisNode redisNode;
    private final String lockKey;
    private final int lockTimeOutS;

    public RedisLock(RedisNode redisNode, String lockKey) {
        this(redisNode, lockKey, 60);
    }

    public RedisLock(RedisNode redisNode, String lockKey, int lockTimeOutS) {
        super();
        this.redisNode = redisNode;
        this.lockKey = lockKey;
        this.lockTimeOutS = lockTimeOutS;
    }

    /** 抢锁；抢到返回 {@code true}（并设置过期时间），否则 {@code false}。失败原因见 DEBUG 日志。 */
    public boolean tryLock() {
        try {
            Long incr = redisNode.incr(lockKey);
            if (incr != null && incr.longValue() == 1L) {
                try {
                    redisNode.expire(lockKey, lockTimeOutS);
                } catch (Throwable t) {
                    // 过期时间没设上：锁仍归本进程，但进程崩了就永久占用 —— 记下来，别静默
                    LOG.debug("<RedisLock> 抢到锁但设置过期时间失败：key={}", lockKey, t);
                }
                return true;
            }
            return false;
        } catch (Throwable t) {
            // 与「没抢到」同口径（见类注释）：不抛，但留下原因
            LOG.debug("<RedisLock> 抢锁失败（Redis 异常，按未抢到处理）：key={}", lockKey, t);
            return false;
        }
    }

    /** 释放锁；Redis 异常同样吞掉并记 DEBUG（关服路径不该因为一把锁失败而中断）。 */
    public void unlock() {
        try {
            redisNode.del(lockKey);
        } catch (Throwable t) {
            LOG.debug("<RedisLock> 释放锁失败：key={}", lockKey, t);
        }
    }

}
