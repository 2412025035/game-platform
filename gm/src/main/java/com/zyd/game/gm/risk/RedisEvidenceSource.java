package com.zyd.game.gm.risk;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.risk.RiskEntitySignal;
import com.zyd.game.risk.RiskSignalReader;

/**
 * <b>决策面的证据来源</b>：按已知实体列表从共享存储读回信号，转成 {@link RiskEvidence}。
 *
 * <h2>为什么需要「已知实体列表」</h2>
 * 决策面不能对 Redis 做 {@code KEYS rs:<product>:sig:*} 扫描（生产上是阻塞命令，且键可能上百万）。
 * 实体从哪来由 {@link EntitySource} 决定（多个来源由 {@link EntitySources} 合并）：
 * 最近有信号的实体索引、在线表、登录失败表……再逐个键读回。
 *
 * <h2>脏数据口径</h2>
 * 键值损坏（{@link RiskEntitySignal#fromKeyValue} 返回 {@code null}）与类型未知的键
 * 一律跳过并计数：一条坏数据不能让整轮决策停摆。
 *
 * <p><b>并发</b>：无状态；{@link RiskSignalReader} 与 {@link EntitySource} 由实现保证线程安全。
 */
public final class RedisEvidenceSource implements java.util.function.Supplier<List<RiskEvidence>> {

    private final RiskSignalReader reader;
    private final EntitySource entities;

    public RedisEvidenceSource(RiskSignalReader reader, EntitySource entities) {
        if (reader == null || entities == null) {
            throw new IllegalArgumentException("reader / entities 不能为空");
        }
        this.reader = reader;
        this.entities = entities;
    }

    @Override
    public List<RiskEvidence> get() {
        List<String[]> wanted = entities.entities();
        if (wanted == null || wanted.isEmpty()) {
            return List.of();
        }
        List<RiskEvidence> out = new ArrayList<>(wanted.size());
        for (String[] pair : wanted) {
            if (pair == null || pair.length < 2) {
                continue;
            }
            RiskEntitySignal signal = reader.read(pair[0], pair[1]).orElse(null);
            if (signal == null) {
                continue;
            }
            RiskEvidence evidence = toEvidence(signal);
            if (evidence != null) {
                out.add(evidence);
            }
        }
        return out;
    }

    /**
     * 信号 → 证据。
     *
     * @return 实体类型未知或证据全零时为 {@code null}（全零不产生结论，不浪费规则评估）
     */
    static RiskEvidence toEvidence(RiskEntitySignal signal) {
        EntityType type;
        try {
            type = EntityType.fromCode(signal.type());
        } catch (IllegalArgumentException e) {
            return null;
        }
        TrustTier trust = "TRUSTED".equals(signal.trustTier()) ? TrustTier.TRUSTED : TrustTier.BASIC;
        RiskEvidence evidence = new RiskEvidence(type, signal.id(), signal.accountCount(),
                signal.loginFailures(), signal.throttleHits(), signal.gateRejects(), 0,
                signal.maxRepeat(), signal.minIntervalMs(), trust);
        return evidence.nonZero().isEmpty() ? null : evidence;
    }
}
