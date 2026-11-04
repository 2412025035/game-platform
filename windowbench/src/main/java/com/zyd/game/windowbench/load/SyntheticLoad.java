package com.zyd.game.windowbench.load;

import com.zyd.game.windowbench.BenchDriverEntry;
import com.zyd.game.windowbench.BenchPlan;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 内置模拟负载：IO 等待 + 可选 CPU 段。
 * <p>
 * 用途是"标定框架自身"，不替代真实业务负载：
 * <ul>
 *   <li>{@code ioMillis} 用 {@link TimeUnit#sleep} 模拟 DB/Redis/RPC 往返。
 *       用 sleep 而不是忙等，是因为虚拟线程在 sleep 时会让出 carrier ——
 *       这正是"IO 型负载不占 CPU"的真实行为，也是大窗口有意义的前提；</li>
 *   <li>{@code cpuMicros} + {@code cpuPercent} 模拟消息体里的 CPU 段（序列化、计算）。
 *       它决定"窗口放大收益到哪为止"：真正并行度受 carrier 池限制（默认 = 核数），
 *       CPU 段越多，窗口加到一定程度后吞吐不再涨、P99 反而变差。</li>
 * </ul>
 * 消息体由本类包裹，因此能分开给出<b>服务时长</b>与<b>排队等待</b>：
 * 提交时刻记在 {@link #submit}，消息体开始/结束时刻记在体內，两者相减即得。
 * <p>
 * 走的是 {@link BenchDriverEntry#invokeBody}，即"提交 → 模块许可 → 邮箱 → dispatcher"的真实路径。
 * <p>
 * 也可以被 {@code --adapterClass=com.zyd.game.windowbench.load.SyntheticLoad} 点名
 * （见无参构造的说明）：那时量到的额度属于<b>驱动模块</b> {@code windowbench}，
 * 用来验证"适配器装载 → 提交 → 许可 → 邮箱"整条链路本身是通的。
 */
public final class SyntheticLoad implements LoadSource {

    /**
     * 防止忙等被 JIT 优化掉的写入点。
     */
    private static volatile long blackhole;

    /**
     * 本次运行的计划，由 {@link #prepare(BenchPlan)} 注入。
     * <p>
     * 放在 prepare 而不是构造器里，是为了让本类也能被 {@code --adapterClass} 点名 ——
     * 适配器加载器要求 public 无参构造（见 {@code load/AdapterLoader}），
     * 而计划本来就由 SPI 的 {@code prepare(plan)} 送进来（它一定先于 {@code submit} 调用）。
     */
    private volatile BenchPlan plan;
    private volatile long[] serviceNanos;
    private volatile long[] queueNanos;

    /**
     * 无参构造：{@code --adapterClass=com.zyd.game.windowbench.load.SyntheticLoad} 的入口。
     * <p>
     * 为什么让内置负载也能被"当适配器"点名：本副本删掉了原版的业务适配器之后，
     * {@code --adapterClass} 一度没有任何可用的目标（只能自己写一个或走 {@code --adapterSource}）。
     * 有了这个构造器，{@code moduleGate --adapterClass=…SyntheticLoad} 这类命令可以直接跑起来，
     * 用来验证"适配器装载 → 提交 → 许可 → 邮箱"整条链路本身是通的
     * （量到的额度属于驱动模块 {@code windowbench}，不是业务模块）。
     */
    public SyntheticLoad() {
    }

    @Override
    public void prepare(BenchPlan plan) {
        this.plan = plan;
        this.serviceNanos = new long[plan.messages()];
        this.queueNanos = new long[plan.messages()];
        // 注册驱动模块（构造入口的副作用），模拟负载没有外部依赖需要预热。
        BenchDriverEntry.of(plan);
    }

    @Override
    public CompletableFuture<?> submit(int index, long actorId) {
        BenchPlan current = plan;
        if (current == null || serviceNanos == null) {
            throw new IllegalStateException("SyntheticLoad 必须先 prepare(plan) 再 submit"
                    + "（--adapterClass 路径下由 BenchRunner 负责调用 prepare）");
        }
        long submittedAt = System.nanoTime();
        return BenchDriverEntry.invokeBody(actorId, () -> {
            long startedAt = System.nanoTime();
            execute(current, index);
            long finishedAt = System.nanoTime();
            // 每条消息的下标唯一且只写一次，因此普通 long[] 足够（不需要原子数组）。
            // 注意：这里不记"提交时刻"本身 —— 排队等待由 startedAt - submittedAt 直接得到，
            // 提交时刻的数组没有读者（原版留了一个只写不读的字段，2026-10-10 删掉）。
            queueNanos[index] = startedAt - submittedAt;
            serviceNanos[index] = finishedAt - startedAt;
            return Boolean.TRUE;
        });
    }

    @Override
    public boolean ownsBody() {
        return true;
    }

    @Override
    public long serviceNanos(int index) {
        return withinRange(index) ? serviceNanos[index] : 0L;
    }

    @Override
    public long queueNanos(int index) {
        return withinRange(index) ? queueNanos[index] : 0L;
    }

    private boolean withinRange(int index) {
        long[] current = serviceNanos;
        return current != null && index >= 0 && index < current.length;
    }

    /**
     * 执行第 {@code index} 条消息的模拟负载（运行在 actor 的串行上下文里）。
     */
    private static void execute(BenchPlan plan, int index) {
        if (isCpuMessage(plan, index)) {
            busyMicros(plan.cpuMicros());
            return;
        }
        if (plan.ioMillis() > 0L) {
            sleepUninterruptibly(plan.ioMillis());
        }
    }

    /**
     * 该序号是否走 CPU 路径（取模而非随机，保证同一份负载可复现、两次运行可比）。
     */
    private static boolean isCpuMessage(BenchPlan plan, int index) {
        if (plan.cpuMicros() <= 0L || plan.cpuPercent() <= 0) {
            return false;
        }
        return Math.floorMod(index, 100) < plan.cpuPercent();
    }

    private static void sleepUninterruptibly(long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        long remaining;
        while ((remaining = deadline - System.nanoTime()) > 0L) {
            try {
                TimeUnit.NANOSECONDS.sleep(remaining);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void busyMicros(long micros) {
        if (micros <= 0L) {
            return;
        }
        long deadline = System.nanoTime() + micros * 1_000L;
        long accumulator = 0L;
        while (System.nanoTime() < deadline) {
            accumulator += 1L;
        }
        blackhole = accumulator;
    }
}
