package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorMailbox;

import java.time.Duration;

/**
 * 生命周期策略的<b>档位表（枚举）</b>。我把时长与判定都写在这里，配置里只写枚举名。
 * <p>
 * 它同时是 {@code actor_runtime.xml} 里 {@code lifecycle} 属性的取值来源 ——
 * 配置写的是<b>常量名</b>（例如 {@code lifecycle="IDLE_30_MIN"}），
 * 所以"有哪些策略"只有这一处定义，加档位就是加一行。
 * <p>
 * <b>为什么用枚举而不是"编码 + 另一张表"</b>（2026-09-24 收敛）：编码表会多一层
 * "编码 → 档位 → 策略"的映射，加策略要动两处，而且"编码写错"只能靠运行期 WARN 才发现。
 * 用枚举名之后：代码里写错是编译期错误；配置里写错由 {@code ActorRuntimeConfig} 打 WARN
 * 并回退 {@link #ALWAYS_ALIVE}（回退保留是有意的：一个笔误不该让服务起不来，但必须可见）。
 * <p>
 * <b>判定也写在这里</b>（{@link #canRecycle}）：{@link ActorMailbox} 只负责"忙不忙"的过滤，
 * 不认识任何具体档位 —— 所以加档位不需要改邮箱。
 * <p>
 * 时长用毫秒存：{@code 0} 是 {@link #ALWAYS_ALIVE} 的哨兵值（= 不回收），其余必须 &gt; 0 ——
 * 小于 1ms 的 {@code Duration} 会被 {@code toMillis()} 截断成 0，那等于"立刻可回收"，
 * 所以在枚举构造期就拒掉（而不是等它在线上把内存清空）。
 */
public enum ActorLifecyclePreset implements ActorLifecyclePolicy {
    /**
     * 永久保活。我把它设成默认：没配生命周期时"不回收"比"按某个猜的时长回收"安全。
     */
    ALWAYS_ALIVE(null),
    /**
     * 空闲 5 分钟回收。我按"业务期可能长时间沉默"留了这个档位，别拿它当心跳超时用。
     */
    IDLE_5_MIN(Duration.ofMinutes(5)),
    /**
     * 空闲 30 分钟回收。我给低频玩法留的档位：回收掉能省内存，但重新加载不该太频繁。
     */
    IDLE_30_MIN(Duration.ofMinutes(30)),
    /**
     * 空闲 2 小时回收。我给"一天只来几次"的模块留的档位。
     */
    IDLE_2_HOUR(Duration.ofHours(2));

    /**
     * 空闲阈值（毫秒）。我用 0 表示不回收，而不是用负数或 null：判据只有一处，读起来最省事。
     */
    private final long idleTimeoutMillis;

    ActorLifecyclePreset(Duration idleTimeout) {
        this.idleTimeoutMillis = idleTimeout == null ? 0L : idleTimeout.toMillis();
        if (idleTimeout != null && idleTimeoutMillis <= 0L) {
            throw new IllegalArgumentException(
                    name() + ": idleTimeout must be > 0 (小于 1ms 的 Duration 会被截断成 0)");
        }
    }

    /**
     * 该档位的空闲阈值（毫秒）。我让 0 表示不回收，与上面的常量口径一致。
     */
    public long idleTimeoutMillis() {
        return idleTimeoutMillis;
    }

    @Override
    public boolean canRecycle(long nowMillis, long lastActiveMillis) {
        return isRecycleEnabled() && nowMillis - lastActiveMillis >= idleTimeoutMillis;
    }

    @Override
    public boolean isRecycleEnabled() {
        return idleTimeoutMillis > 0L;
    }

    @Override
    public boolean needsLastActiveMillis() {
        return idleTimeoutMillis > 0L;
    }
}
