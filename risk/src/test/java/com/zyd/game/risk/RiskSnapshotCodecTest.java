package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.Set;
import org.junit.Test;
import com.zyd.game.risk.Feature;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSnapshot;
import com.zyd.game.risk.RiskSnapshotCodec;
import com.zyd.game.risk.RiskWhitelist;
import com.zyd.game.risk.WhitelistEntry;
import com.zyd.game.risk.WhitelistTargetType;

/** 编解码：往返一致、脏行跳过、未知键忽略、空白为空快照。 */
public class RiskSnapshotCodecTest {

    @Test
    public void roundTrip() {
        RiskSnapshot snapshot = new RiskSnapshot(
                Map.of(12345L, RiskLevel.L2_THROTTLE, 7L, RiskLevel.L3_RESTRICT_FEATURE),
                Set.of(Feature.MAIL, Feature.REWARD),
                new RiskWhitelist(java.util.List.of(new WhitelistEntry(
                        WhitelistTargetType.ACCOUNT_ID, "42", "bench", 0L, "tester", "压测:500并发"))));

        RiskSnapshot decoded = RiskSnapshotCodec.decode(RiskSnapshotCodec.encode(snapshot));

        assertEquals(snapshot.levels(), decoded.levels());
        assertEquals(snapshot.disabledFeatures(), decoded.disabledFeatures());
        assertEquals(1, decoded.whitelist().size());
        WhitelistEntry entry = decoded.whitelist().entries().get(0);
        assertEquals("原因里的冒号不能被截断", "压测:500并发", entry.reason());
    }

    @Test
    public void blankIsEmpty() {
        assertEquals(RiskSnapshot.EMPTY, RiskSnapshotCodec.decode(null));
        assertEquals(RiskSnapshot.EMPTY, RiskSnapshotCodec.decode("  \n # comment\n"));
    }

    @Test
    public void skipsDirtyLinesButKeepsRest() {
        RiskSnapshot decoded = RiskSnapshotCodec.decode("""
                level=1:L2_THROTTLE
                level=bad
                level=2:NOT_A_LEVEL
                disabled=MAIL,NOPE
                disabled=REWARD
                whitelist=broken
                unknown=whatever
                """);
        assertEquals(1, decoded.levels().size());
        assertEquals(RiskLevel.L2_THROTTLE, decoded.levelOf(1L));
        assertTrue("整行非法的 disabled 被跳过，合法的后续行保留",
                decoded.disabledFeatures().equals(Set.of(Feature.REWARD)));
        assertTrue(decoded.whitelist().entries().isEmpty());
    }

    @Test
    public void mergesRepeatedKeys() {
        RiskSnapshot decoded = RiskSnapshotCodec.decode("disabled=MAIL\ndisabled=REWARD\nlevel=1:L2_THROTTLE\nlevel=2:L4_CHALLENGE\n");
        assertEquals(Set.of(Feature.MAIL, Feature.REWARD), decoded.disabledFeatures());
        assertEquals(RiskLevel.L4_CHALLENGE, decoded.levelOf(2L));
    }

    @Test
    public void missingLevelIsNormal() {
        assertEquals(RiskLevel.L0_NORMAL, RiskSnapshot.EMPTY.levelOf(999L));
    }

    @Test
    public void entityLevelsRoundTrip() {
        RiskSnapshot snapshot = new RiskSnapshot(
                Map.of(7L, RiskLevel.L3_RESTRICT_FEATURE), Set.of(),
                RiskWhitelist.EMPTY,
                Map.of(new EntityKey("a", "9001"), RiskLevel.L4_CHALLENGE,
                        new EntityKey("d", "device-1"), RiskLevel.L2_THROTTLE));

        RiskSnapshot decoded = RiskSnapshotCodec.decode(RiskSnapshotCodec.encode(snapshot));

        assertEquals(snapshot.entityLevels(), decoded.entityLevels());
        assertEquals(RiskLevel.L4_CHALLENGE, decoded.levelOf("a", "9001"));
        assertEquals(RiskLevel.L0_NORMAL, decoded.levelOf("a", "unknown"));
        assertEquals(snapshot.levels(), decoded.levels());
    }

    @Test
    public void v1TextDecodesWithEmptyEntityLevels() {
        RiskSnapshot decoded = RiskSnapshotCodec.decode("level=1:L2_THROTTLE\ndisabled=MAIL\n");
        assertEquals(Map.of(1L, RiskLevel.L2_THROTTLE), decoded.levels());
        assertTrue(decoded.entityLevels().isEmpty());
        assertTrue("没有实体行时不输出 v2 字段", !decoded.hasEntityLevels());
    }

    @Test
    public void noEntityLevelsEncodesAsV1() {
        RiskSnapshot v1 = new RiskSnapshot(Map.of(1L, RiskLevel.L2_THROTTLE), Set.of(Feature.MAIL),
                RiskWhitelist.EMPTY);
        String text = RiskSnapshotCodec.encode(v1);
        assertTrue("v1 兼容：不出现 entity 行", !text.contains("entity="));
        assertEquals("level=1:L2_THROTTLE\ndisabled=MAIL\n", text);
    }

    @Test
    public void dirtyEntityLineIsSkipped() {
        RiskSnapshot decoded = RiskSnapshotCodec.decode("""
                entity=a:1:L4_CHALLENGE
                entity=broken
                entity=::L4_CHALLENGE
                entity=d:2:NOT_A_LEVEL
                """);
        assertEquals(1, decoded.entityLevels().size());
        assertEquals(RiskLevel.L4_CHALLENGE, decoded.levelOf("a", "1"));
    }
}
