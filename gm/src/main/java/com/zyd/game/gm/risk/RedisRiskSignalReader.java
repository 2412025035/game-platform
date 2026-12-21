package com.zyd.game.gm.risk;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskEntitySignal;
import com.zyd.game.risk.RiskSignalReader;

/**
 * <b>决策面信号读取端（GM）</b>：从会话 Redis 按来源读实体信号，合并成一个证据。
 *
 * <h2>为什么读多个键</h2>
 * 写入方按来源分键（{@code rs:<product>:sig:<type>:<id>:<src>}）：游戏服写 {@code gs}、登录服写 {@code ls}。
 * 只读一个键会漏掉另一方的信号；读回来用 {@link RiskEntitySignal#merge} 合并
 * （计数取最大、间隔取最小、窗口旧的丢弃）。
 *
 * <h2>已知来源是哪里来的</h2>
 * {@code sources} 与 {@code product} 都是部署配置（默认来源 {@code gs, ls}、默认产品
 * {@link RiskEntitySignal#DEFAULT_PRODUCT}），不是键扫描：
 * 读取方永远不知道「还有谁在写」，要新增来源就加配置。
 *
 * <p><b>失败语义</b>：Redis 不可达时异常向上抛（与 {@link RedisNode} 的约定一致），
 * 由 {@code RiskDecisionJob} 整轮吞掉并记录，下一轮照常。单个键的值损坏时跳过它，
 * 不影响其它来源。
 */
public final class RedisRiskSignalReader implements RiskSignalReader {

    /** 默认来源名单：游戏服与登录服。 */
    public static final List<String> DEFAULT_SOURCES = List.of("gs", "ls");

    private final RedisNode redis;

    private final String product;

    private final List<String> sources;

    public RedisRiskSignalReader(RedisNode redis) {
        this(redis, RiskEntitySignal.DEFAULT_PRODUCT, DEFAULT_SOURCES);
    }

    /**
     * @param product 产品短名；{@code null / 空} 用默认值
     * @param sources 已知写入方短名；空则用 {@link #DEFAULT_SOURCES}
     */
    public RedisRiskSignalReader(RedisNode redis, String product, List<String> sources) {
        if (redis == null) {
            throw new IllegalArgumentException("redis 不能为空");
        }
        this.redis = redis;
        this.product = product == null || product.isBlank()
                ? RiskEntitySignal.DEFAULT_PRODUCT : product.trim();
        List<String> cleaned = new ArrayList<>();
        for (String source : sources == null ? List.<String>of() : sources) {
            if (source != null && !source.isBlank() && !cleaned.contains(source.trim())) {
                cleaned.add(source.trim());
            }
        }
        this.sources = cleaned.isEmpty() ? DEFAULT_SOURCES : List.copyOf(cleaned);
    }

    @Override
    public Optional<RiskEntitySignal> read(String type, String id) {
        List<RiskEntitySignal> signals = new ArrayList<>(sources.size());
        for (String source : sources) {
            collect(RiskEntitySignal.key(product, type, id, source), signals);
        }
        return Optional.ofNullable(RiskEntitySignal.merge(signals));
    }

    private void collect(String key, List<RiskEntitySignal> signals) {
        String raw = redis.get(key);
        if (raw == null) {
            return;
        }
        RiskEntitySignal signal = RiskEntitySignal.fromKeyValue(key, raw);
        if (signal != null) {
            signals.add(signal);
        }
    }
}
