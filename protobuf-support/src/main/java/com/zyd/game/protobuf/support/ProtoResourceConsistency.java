package com.zyd.game.protobuf.support;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 重载后的<b>一致性自检</b>：映射表里有多少条 {@code cmd} 指向描述符池里不存在的消息。
 *
 * <h2>为什么需要它</h2>
 * 两个池的重载语义<b>相反</b>：{@link ProtobufDescriptorPool#loadFiles} 整体替换，
 * {@link ProtobufMappingPool#loadFiles} 累积（旧 {@code cmd} 保留）。于是协议里<b>删掉</b>
 * 一个消息后再重载，映射仍然把那个 {@code cmd} 指向已经不存在的类型 —— 而
 * <b>重载本身不会报任何错</b>：描述符池换表成功、映射池合并成功，两边都是"成功"。
 * 症状要等到第一条该 {@code cmd} 的请求进来才出现（{@code cmd} 查得到类名、建消息报
 * type not exist），且看起来像业务故障而不是部署错误。
 *
 * <p>本类把这条不一致变成一条可读的计数 + 前几条样例，供调用方在重载后立刻告警。
 *
 * <h2>为什么只报不清</h2>
 * 自动删掉"映射有、协议没有"的条目会让这个部署错误被悄悄修好 —— 下一次改协议仍然踩同一脚，
 * 而且删掉之后就再也查不出"协议里原本有什么"。调用方要的是<b>告诉运维</b>，
 * 不是替运维决定哪条该删。所以这里只读。
 *
 * <h2>并发</h2>
 * 只读两个池的 {@code volatile} 快照，不加锁。两次读之间若正好有人重载，得到的是
 * "某一次组合"——可能多报或少报几条。这只用于告警，不用于判定正确性，
 * 所以不为它引入锁（重载是低频操作，加锁的收益不抵"读路径上多一把锁"的代价）。
 */
public final class ProtoResourceConsistency {

    /** 样例最多留几条：告警要能看出"是哪一类"，但不需要把几千条全打进日志。 */
    private static final int SAMPLE_LIMIT = 5;

    private ProtoResourceConsistency() {
    }

    /** 一次自检的结果（不可变）。 */
    public static final class Report {

        private final int mappingCount;

        private final int danglingCount;

        private final List<String> samples;

        Report(int mappingCount, int danglingCount, List<String> samples) {
            this.mappingCount = mappingCount;
            this.danglingCount = danglingCount;
            this.samples = Collections.unmodifiableList(new ArrayList<String>(samples));
        }

        /** 映射表里被检查的条目总数（上下行两张表合计）。 */
        public int mappingCount() {
            return mappingCount;
        }

        /** 指向不存在消息的条目数；{@code 0} 表示一致。 */
        public int danglingCount() {
            return danglingCount;
        }

        /** 前几条悬空条目（最多 {@code SAMPLE_LIMIT} 条），形如 {@code REQUEST C_X -> a.b.Msg}。 */
        public List<String> samples() {
            return samples;
        }

        /** 一行摘要，直接进告警日志。 */
        public String summary() {
            StringBuilder sb = new StringBuilder(96);
            sb.append("mappings=").append(mappingCount).append(" dangling=").append(danglingCount);
            if (!samples.isEmpty()) {
                sb.append(" samples=").append(samples);
                if (danglingCount > samples.size()) {
                    sb.append(" (只列前 ").append(samples.size()).append(" 条)");
                }
            }
            return sb.toString();
        }

        @Override
        public String toString() {
            return "<ProtoResourceConsistency.Report> " + summary();
        }
    }

    /**
     * 检查两个池是否一致。
     *
     * @return 条目总数、悬空条数与样例（永不为 {@code null}）
     */
    public static Report check() {
        int mappingCount = 0;
        int danglingCount = 0;
        List<String> samples = new ArrayList<String>(SAMPLE_LIMIT);
        for (ProtobufMappingPool.ProtobufMappingType type : ProtobufMappingPool.ProtobufMappingType.values()) {
            for (Map.Entry<String, String> entry
                    : ProtobufMappingPool.instance.getCmd2MsgByMappingType(type).entrySet()) {
                mappingCount++;
                if (ProtobufDescriptorPool.instance.getDescriptor(entry.getValue()) != null) {
                    continue;
                }
                danglingCount++;
                if (samples.size() < SAMPLE_LIMIT) {
                    samples.add(type + " " + entry.getKey() + " -> " + entry.getValue());
                }
            }
        }
        return new Report(mappingCount, danglingCount, samples);
    }
}
