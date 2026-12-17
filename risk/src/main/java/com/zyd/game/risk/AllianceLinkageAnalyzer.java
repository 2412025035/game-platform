package com.zyd.game.risk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * <b>联盟关联分析（纯计算）</b>：同一联盟里，成员之间共享了多少「不该共享」的身份维度。
 *
 * <h2>各维度为什么权重不同</h2>
 * <ul>
 *   <li><b>同设备</b>（{@code deviceId} / {@code FacilityId}）：最强证据。一台设备挂多个号进同一个联盟，
 *       几乎只能是小号簇；正常玩家很少共用设备。</li>
 *   <li><b>同 IP</b>：<b>最弱</b>。网吧、公司、家庭路由、运营商 NAT 都会让大量正常玩家落在同一个 IP 上，
 *       单独命中的信息量很低，只应作为旁证与其它维度叠加，绝不能单独处置。</li>
 *   <li><b>同账号下的分号</b>：<b>默认几乎不计分</b>（权重 1）。同一账号玩多个角色是正常玩法，
 *       把它当风险会大面积误伤；保留计数只为排查时能看见。</li>
 * </ul>
 *
 * <h2>为什么按「组」而不是两两配对</h2>
 * n 个成员共享一个维度时，两两配对是 {@code n(n-1)/2} 条证据，会把一个 20 人的网吧联盟放大成 190 条。
 * 按组记 {@code (n-1)} 条，既线性又可解释（「这一组里多了几个人」）。
 *
 * <h2>这只是特征，不是判定</h2>
 * 本类只输出分数与证据拆分，不限制任何功能。处置必须由风控服务结合设备、行为、资源流向一起判断，
 * 且要能申诉。
 *
 * <p><b>并发</b>：无状态，纯函数。
 */
public final class AllianceLinkageAnalyzer {

    /** 身份维度。 */
    public enum Dimension {
        /** 设备指纹。 */
        DEVICE,
        /** IP。 */
        IP,
        /** 账号（同一账号下的不同角色）。 */
        ACCOUNT
    }

    /**
     * 一个在线（或近期活跃）成员的事实。
     *
     * @param userId    玩家 id
     * @param allianceId 所属联盟
     * @param deviceId  设备指纹；拿不到为 {@code null}
     * @param ip        客户端 IP；拿不到为 {@code null}
     * @param accountId 账号 id；拿不到为 {@code 0}
     */
    public record Member(long userId, long allianceId, String deviceId, String ip, long accountId) {

        public Member {
            if (userId <= 0) {
                throw new IllegalArgumentException("userId 必须为正：" + userId);
            }
            if (allianceId <= 0) {
                throw new IllegalArgumentException("allianceId 必须为正：" + allianceId);
            }
        }
    }

    /**
     * 各维度的权重（一组成员每多一人记一次）。
     *
     * @param device  同设备
     * @param ip      同 IP
     * @param account 同账号
     */
    public record Weights(int device, int ip, int account) {

        /** 默认：设备最强、IP 最弱、同账号几乎不计。 */
        public static final Weights DEFAULT = new Weights(10, 2, 1);

        public Weights {
            if (device < 0 || ip < 0 || account < 0) {
                throw new IllegalArgumentException("权重不能为负");
            }
        }
    }

    /**
     * 一个联盟的关联结论。
     *
     * @param allianceId 联盟
     * @param members    参与分析的成员数
     * @param score      加权总分
     * @param evidence   各维度的证据条数（组内人数 - 1 的和）
     * @param sharedGroups 各维度命中的组数（组内人数 &gt;= 2）
     */
    public record AllianceRisk(long allianceId, int members, long score,
                               Map<Dimension, Long> evidence, Map<Dimension, Integer> sharedGroups) {

        public AllianceRisk {
            evidence = evidence == null ? Map.of() : Map.copyOf(evidence);
            sharedGroups = sharedGroups == null ? Map.of() : Map.copyOf(sharedGroups);
        }

        /** 同设备命中的证据数（排查时最常看的那个）。 */
        public long deviceEvidence() {
            return evidence.getOrDefault(Dimension.DEVICE, 0L);
        }
    }

    private final Weights weights;

    public AllianceLinkageAnalyzer(Weights weights) {
        this.weights = weights == null ? Weights.DEFAULT : weights;
    }

    public static AllianceLinkageAnalyzer defaults() {
        return new AllianceLinkageAnalyzer(Weights.DEFAULT);
    }

    /**
     * 分析。
     *
     * @param members 成员事实（可空；同一玩家出现多次时以第一次为准）
     * @return 按分数降序、联盟 id 升序排列的结论
     */
    public List<AllianceRisk> analyze(List<Member> members) {
        if (members == null || members.isEmpty()) {
            return List.of();
        }
        Map<Long, List<Member>> byAlliance = new LinkedHashMap<>();
        for (Member member : members) {
            if (member != null) {
                byAlliance.computeIfAbsent(member.allianceId(), k -> new ArrayList<>()).add(member);
            }
        }
        List<AllianceRisk> risks = new ArrayList<>(byAlliance.size());
        byAlliance.forEach((allianceId, group) ->
                risks.add(scoreOf(allianceId, group)));
        risks.sort(Comparator.comparingLong(AllianceRisk::score).reversed()
                .thenComparingLong(AllianceRisk::allianceId));
        return risks;
    }

    private AllianceRisk scoreOf(long allianceId, List<Member> group) {
        Map<Dimension, Long> evidence = new EnumMap<>(Dimension.class);
        Map<Dimension, Integer> groups = new EnumMap<>(Dimension.class);
        for (Dimension dimension : Dimension.values()) {
            evidence.put(dimension, 0L);
            groups.put(dimension, 0);
        }
        countGroup(group, Dimension.DEVICE, Member::deviceId, evidence, groups);
        countGroup(group, Dimension.IP, Member::ip, evidence, groups);
        countGroup(group, Dimension.ACCOUNT,
                member -> member.accountId() > 0 ? Long.toString(member.accountId()) : null,
                evidence, groups);
        long score = evidence.get(Dimension.DEVICE) * weights.device()
                + evidence.get(Dimension.IP) * weights.ip()
                + evidence.get(Dimension.ACCOUNT) * weights.account();
        return new AllianceRisk(allianceId, group.size(), score, evidence, groups);
    }

    private static void countGroup(List<Member> group, Dimension dimension,
                                   java.util.function.Function<Member, String> keyOf,
                                   Map<Dimension, Long> evidence, Map<Dimension, Integer> groups) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Member member : group) {
            String key = keyOf.apply(member);
            if (key != null && !key.isBlank() && !"0.0.0.0".equals(key.trim())) {
                counts.merge(key.trim(), 1, Integer::sum);
            }
        }
        long evidenceCount = 0;
        int sharedGroups = 0;
        for (int size : counts.values()) {
            if (size >= 2) {
                evidenceCount += size - 1;
                sharedGroups++;
            }
        }
        evidence.merge(dimension, evidenceCount, Long::sum);
        groups.merge(dimension, sharedGroups, Integer::sum);
    }

    /** 便于日志：一行摘要。 */
    public static String describe(AllianceRisk risk) {
        Objects.requireNonNull(risk, "risk");
        return "alliance=" + risk.allianceId() + " members=" + risk.members()
                + " score=" + risk.score()
                + " device=" + risk.evidence().getOrDefault(Dimension.DEVICE, 0L)
                + " ip=" + risk.evidence().getOrDefault(Dimension.IP, 0L)
                + " account=" + risk.evidence().getOrDefault(Dimension.ACCOUNT, 0L);
    }
}
