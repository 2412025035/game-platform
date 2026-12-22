package com.zyd.game.gm.user;

import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * GM 物品命令观测指标（复用 Spring Boot Actuator 的 {@link MeterRegistry}）。
 *
 * <ul>
 *   <li>{@code gm.item.command.status}：按状态计数的命令数（tag {@code status}）；</li>
 *   <li>{@code gm.item.command.unfinished}：未定案命令总数（ACCEPTED / PROCESSING / UNKNOWN）；</li>
 *   <li>{@code gm.item.command.oldest.unfinished.age}：最老未定案命令的等待秒数（0 = 没有未定案）。</li>
 * </ul>
 *
 * <p><b>scrape 时查库</b>：GM 管理端 QPS 很低，Gauge 每次抓取读一次数据库；库不可用时
 * {@link GmItemCommandStore} 的实现返回 0，不会让抓取失败，也不会把异常带进指标出口。
 * 不输出完整载荷（ItemsText 等敏感/大字段不进 tag 或日志）。
 */
public final class GmItemCommandMetrics {

    private static final List<GmItemCommandStatus> UNFINISHED = List.of(
            GmItemCommandStatus.ACCEPTED, GmItemCommandStatus.PROCESSING, GmItemCommandStatus.UNKNOWN);

    private final GmItemCommandStore store;

    private final LongSupplier clockMs;

    public GmItemCommandMetrics(GmItemCommandStore store, MeterRegistry registry, LongSupplier clockMs) {
        this.store = Objects.requireNonNull(store, "store 不能为 null");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs 不能为 null");
        if (registry != null) {
            register(registry);
        }
    }

    private void register(MeterRegistry registry) {
        for (GmItemCommandStatus status : GmItemCommandStatus.values()) {
            Gauge.builder("gm.item.command.status", store, s -> safeCount(s, status))
                    .description("GM item commands in each status")
                    .tag("status", status.name())
                    .register(registry);
        }
        Gauge.builder("gm.item.command.unfinished", store, GmItemCommandMetrics::unfinishedCount)
                .description("Unfinished GM item commands (ACCEPTED / PROCESSING / UNKNOWN)")
                .register(registry);
        Gauge.builder("gm.item.command.oldest.unfinished.age", store, s -> oldestAgeSeconds(s, clockMs))
                .description("Age in seconds of the oldest unfinished GM item command")
                .baseUnit("seconds")
                .register(registry);
    }

    private static double safeCount(GmItemCommandStore store, GmItemCommandStatus status) {
        try {
            return store.countByStatus(status);
        } catch (RuntimeException e) {
            return 0.0;
        }
    }

    private static double unfinishedCount(GmItemCommandStore store) {
        long total = 0L;
        for (GmItemCommandStatus status : UNFINISHED) {
            total += (long) safeCount(store, status);
        }
        return total;
    }

    private static double oldestAgeSeconds(GmItemCommandStore store, LongSupplier clockMs) {
        try {
            long oldest = store.oldestUnfinishedCreatedAtMs();
            if (oldest <= 0L) {
                return 0.0;
            }
            return Math.max(0.0, (clockMs.getAsLong() - oldest) / 1000.0);
        } catch (RuntimeException e) {
            return 0.0;
        }
    }
}
