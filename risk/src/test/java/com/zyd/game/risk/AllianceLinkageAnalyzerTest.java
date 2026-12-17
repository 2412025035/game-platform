package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

import com.zyd.game.risk.AllianceLinkageAnalyzer.AllianceRisk;
import com.zyd.game.risk.AllianceLinkageAnalyzer.Dimension;
import com.zyd.game.risk.AllianceLinkageAnalyzer.Member;
import com.zyd.game.risk.AllianceLinkageAnalyzer.Weights;
import com.zyd.game.risk.AllianceLinkageAnalyzer;

/** 联盟关联：设备权重最高、同 IP 最弱、同账号几乎不计，且按组计数而不是两两配对。 */
public class AllianceLinkageAnalyzerTest {

    private static Member member(long userId, long allianceId, String device, String ip, long account) {
        return new Member(userId, allianceId, device, ip, account);
    }

    @Test
    public void sharedDeviceDominatesSharedIp() {
        List<AllianceRisk> device = AllianceLinkageAnalyzer.defaults().analyze(List.of(
                member(1, 100, "dev-a", "1.1.1.1", 1),
                member(2, 100, "dev-a", "2.2.2.2", 2)));
        List<AllianceRisk> ip = AllianceLinkageAnalyzer.defaults().analyze(List.of(
                member(1, 100, "dev-a", "1.1.1.1", 1),
                member(2, 100, "dev-b", "1.1.1.1", 2)));

        assertTrue("同设备应比同 IP 分高", device.get(0).score() > ip.get(0).score());
        assertEquals(1L, device.get(0).deviceEvidence());
    }

    @Test
    public void sameAccountScoresAlmostNothing() {
        AllianceRisk risk = AllianceLinkageAnalyzer.defaults().analyze(List.of(
                member(1, 100, "dev-a", "1.1.1.1", 42),
                member(2, 100, "dev-b", "2.2.2.2", 42))).get(0);

        assertEquals("同账号权重默认 1", 1L, (long) risk.evidence().get(Dimension.ACCOUNT));
        assertEquals("同账号不应主导分数", 1, risk.score());
    }

    @Test
    public void countsGroupsNotPairs() {
        // 20 个号共用一台设备：证据应是 19 条，而不是两两配对的 190 条。
        java.util.List<Member> members = new java.util.ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            members.add(member(i, 100, "same-device", "ip-" + i, i));
        }
        AllianceRisk risk = AllianceLinkageAnalyzer.defaults().analyze(members).get(0);

        assertEquals(19L, risk.deviceEvidence());
        assertEquals(19 * Weights.DEFAULT.device(), risk.score());
        assertEquals(1, (int) risk.sharedGroups().get(Dimension.DEVICE));
    }

    @Test
    public void missingDimensionIsIgnored() {
        AllianceRisk risk = AllianceLinkageAnalyzer.defaults().analyze(List.of(
                member(1, 100, null, null, 0),
                member(2, 100, null, null, 0))).get(0);

        assertEquals("拿不到的维度不参与匹配", 0L, risk.score());
    }

    @Test
    public void zeroIpIsNotAGroup() {
        AllianceRisk risk = AllianceLinkageAnalyzer.defaults().analyze(List.of(
                member(1, 100, null, "0.0.0.0", 0),
                member(2, 100, null, "0.0.0.0", 0))).get(0);

        assertEquals(0L, (long) risk.evidence().get(Dimension.IP));
    }

    @Test
    public void alliancesAreSortedByScoreDescending() {
        List<AllianceRisk> risks = AllianceLinkageAnalyzer.defaults().analyze(List.of(
                member(1, 100, null, "1.1.1.1", 0),
                member(2, 100, null, "1.1.1.1", 0),
                member(3, 200, "dev-x", "2.2.2.2", 0),
                member(4, 200, "dev-x", "3.3.3.3", 0)));

        assertEquals(200L, risks.get(0).allianceId());
        assertEquals(100L, risks.get(1).allianceId());
    }

    @Test
    public void weightsMustBeNonNegative() {
        org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> new Weights(-1, 1, 1));
    }

    @Test
    public void memberRejectsInvalidIds() {
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> member(0, 100, null, null, 0));
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> member(1, 0, null, null, 0));
    }

    @Test
    public void describeIsStable() {
        AllianceRisk risk = AllianceLinkageAnalyzer.defaults().analyze(List.of(
                member(1, 100, "d", "1.1.1.1", 0),
                member(2, 100, "d", "1.1.1.1", 0))).get(0);
        assertTrue(AllianceLinkageAnalyzer.describe(risk).contains("alliance=100"));
        assertTrue(AllianceLinkageAnalyzer.describe(risk).contains("device=1"));
    }
}
