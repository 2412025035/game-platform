package com.zyd.game.windowbench;

import com.zyd.game.actor.ActorLane;

/**
 * 一次基准运行的完整输入（不可变）。
 * <p>
 * 它同时承担"父子进程之间的参数传递"职责：父进程解析命令行、生成每个窗口的计划，
 * 再把它序列化成子进程的命令行参数（{@link #toChildArgs}）。
 */
public record BenchPlan(
        int window,
        ActorLane profile,
        int messages,
        int actors,
        long ioMillis,
        long cpuMicros,
        int cpuPercent,
        int modulePermit,
        String targetModule,
        int mailboxCapacity,
        int readyQueueCapacity,
        long timeoutMs,
        String adapterClass,
        String adapterSource
) {
    /**
     * 默认窗口扫描序列（覆盖"过小 → 充足 → 过剩"）。
     */
    public static final int[] DEFAULT_WINDOWS = {16, 32, 64, 128, 256, 512,1024,2048,4096,8192,16384};

    /**
     * 默认的"被测模块"：基准自己的驱动模块。
     * <p>
     * 模拟负载投的就是这个模块，所以不指定目标模块时，额度闸门测的是它 ——
     * 这也是 {@code moduleGate} 一直以来的语义。
     */
    public static final String DRIVER_MODULE = "windowbench";

    /**
     * 只改窗口，其余参数不变（扫描用）。
     */
    public BenchPlan withWindow(int newWindow) {
        return new BenchPlan(newWindow, profile, messages, actors, ioMillis, cpuMicros, cpuPercent,
                modulePermit, targetModule, mailboxCapacity, readyQueueCapacity, timeoutMs,
                adapterClass, adapterSource);
    }

    /**
     * 只改模块额度，其余不变（{@code moduleGate} / {@code advise} 命令用）。
     */
    public BenchPlan withModulePermit(int newModulePermit) {
        return new BenchPlan(window, profile, messages, actors, ioMillis, cpuMicros, cpuPercent,
                newModulePermit, targetModule, mailboxCapacity, readyQueueCapacity, timeoutMs,
                adapterClass, adapterSource);
    }

    /**
     * 指定 cap 闸门作用在哪个 actorType（{@code advise} 扫业务类型时用）。
     * <p>
     * 不指定时就是 {@link #DRIVER_MODULE}。指定后，子进程临时配置会为该类型写
     * {@code <Type cap="..."/>}；未指定 modulePermit 时不写 Type，类型共享 lane。
     */
    public BenchPlan withTargetModule(String newTargetModule) {
        return new BenchPlan(window, profile, messages, actors, ioMillis, cpuMicros, cpuPercent,
                modulePermit, newTargetModule, mailboxCapacity, readyQueueCapacity, timeoutMs,
                adapterClass, adapterSource);
    }

    /**
     * 实际生效的"被测模块"名：空表示用默认的驱动模块。
     */
    public String effectiveTargetModule() {
        return targetModule == null || targetModule.isBlank() ? DRIVER_MODULE : targetModule.trim();
    }

    /**
     * 是否使用真实业务适配器（否则用内置模拟负载）。
     * <p>
     * 两个来源任一存在即为真：{@code --adapterClass}（已编译好的类）
     * 与 {@code --adapterSource}（源码，由工具就地编译）。
     */
    public boolean usesAdapter() {
        return (adapterClass != null && !adapterClass.isBlank())
                || (adapterSource != null && !adapterSource.isBlank());
    }

    /**
     * 目标 actor 数字 id：按序号轮转到 {@code actors} 个 actor 上。
     * <p>
     * 用取模而不是随机，保证同一份负载可复现（跑两次结果可比）。
     */
    public long actorIdOf(int index) {
        return Math.floorMod(index, Math.max(1, actors));
    }

    /**
     * 按窗口与负载规模推导等待上限：给 5 倍余量、60s 下限。
     * <p>
     * 太短会把"还没跑完"误判成吞吐下降；太长会让失败的场景拖很久。
     */
    public static long defaultTimeoutMs(int window, int messages, long ioMillis, long cpuMicros, boolean usesAdapter) {
        double perMessageMs = ioMillis + cpuMicros / 1_000.0d;
        // 真实负载的下游耗时不可知，不能按模拟参数估，给一个宽松的固定值。
        double expectedMs = usesAdapter
                ? messages * 1.0d / Math.max(1, window) * 100.0d
                : messages * Math.max(perMessageMs, 0.05d) / Math.max(1, window);
        return Math.max(60_000L, (long) (expectedMs * 5.0d));
    }

    /**
     * 序列化成子进程命令行参数（不含 java 与 main class）。
     */
    public String[] toChildArgs(String command) {
        java.util.List<String> args = new java.util.ArrayList<>();
        args.add(command);
        args.add("--window=" + window);
        args.add("--profile=" + profile);
        args.add("--messages=" + messages);
        args.add("--actors=" + actors);
        args.add("--io=" + ioMillis);
        args.add("--cpu=" + cpuMicros);
        args.add("--cpuPercent=" + cpuPercent);
        args.add("--modulePermit=" + modulePermit);
        args.add("--targetModule=" + effectiveTargetModule());
        args.add("--mailbox=" + mailboxCapacity);
        args.add("--readyQueue=" + readyQueueCapacity);
        args.add("--timeout=" + timeoutMs);
        if (adapterClass != null && !adapterClass.isBlank()) {
            args.add("--adapterClass=" + adapterClass);
        }
        if (adapterSource != null && !adapterSource.isBlank()) {
            args.add("--adapterSource=" + adapterSource);
        }
        return args.toArray(new String[0]);
    }
}
