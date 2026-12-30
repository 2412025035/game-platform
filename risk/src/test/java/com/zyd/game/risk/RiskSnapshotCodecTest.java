package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

/** 编解码：唯一 entity= 文本、往返一致、脏行跳过、未知键忽略、空白为空快照。 */
public class RiskSnapshotCodecTest {

    @Test
    public void roundTrip() {
        RiskSnapshot snapshot = new RiskSnapshot(
                Set.of(Feature.MAIL, Feature.REWARD),
                new RiskWhitelist(List.of(new WhitelistEntry(
                        WhitelistTargetType.ACCOUNT_ID, "42", "bench", 0L, "tester", "压测:500并发"))),
                Map.of(new EntityKey("u", "12345"), RiskLevel.L2_THROTTLE,
                        new EntityKey("u", "7"), RiskLevel.L3_RESTRICT_FEATURE));

        RiskSnapshot decoded = RiskSnapshotCodec.decode(RiskSnapshotCodec.encode(snapshot));

        assertEquals(snapshot.entityLevels(), decoded.entityLevels());
        assertEquals(snapshot.disabledFeatures(), decoded.disabledFeatures());
        assertEquals(RiskLevel.L2_THROTTLE, decoded.levelOf(12345L));
        assertEquals(RiskLevel.L3_RESTRICT_FEATURE, decoded.levelOf(7L));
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
                entity=u:1:L2_THROTTLE
                entity=bad
                entity=a:2:NOT_A_LEVEL
                disabled=MAIL,NOPE
                disabled=REWARD
                whitelist=broken
                unknown=whatever
                """);
        assertEquals(1, decoded.entityLevels().size());
        assertEquals(RiskLevel.L2_THROTTLE, decoded.levelOf(1L));
        assertTrue("整行非法的 disabled 被跳过，合法的后续行保留",
                decoded.disabledFeatures().equals(Set.of(Feature.REWARD)));
        assertTrue(decoded.whitelist().entries().isEmpty());
    }

    @Test
    public void mergesRepeatedKeys() {
        RiskSnapshot decoded = RiskSnapshotCodec.decode(
                "disabled=MAIL\ndisabled=REWARD\nentity=u:1:L2_THROTTLE\nentity=u:2:L4_CHALLENGE\n");
        assertEquals(Set.of(Feature.MAIL, Feature.REWARD), decoded.disabledFeatures());
        assertEquals(RiskLevel.L4_CHALLENGE, decoded.levelOf(2L));
    }

    @Test
    public void missingLevelIsNormal() {
        assertEquals(RiskLevel.L0_NORMAL, RiskSnapshot.EMPTY.levelOf(999L));
    }

    @Test
    public void playerDimensionIsWrittenOnlyAsEntityLine() {
        RiskSnapshot snapshot = new RiskSnapshot(Set.of(Feature.MAIL), RiskWhitelist.EMPTY,
                Map.of(new EntityKey("u", "1"), RiskLevel.L2_THROTTLE));

        String text = RiskSnapshotCodec.encode(snapshot);

        assertTrue("玩家维度只写 entity=u 行：" + text, text.startsWith("entity=u:1:L2_THROTTLE\n"));
        assertFalse("不再写 v1 的 level= 行", text.contains("\nlevel="));
        assertEquals(RiskLevel.L2_THROTTLE, RiskSnapshotCodec.decode(text).levelOf(1L));
    }

    @Test
    public void legacyV1LevelLinesAreNotReadAnymore() {
        RiskSnapshot decoded = RiskSnapshotCodec.decode("level=1:L2_THROTTLE\ndisabled=MAIL\n"
                + "entity=a:100:L3_RESTRICT_FEATURE\n");
        assertEquals("v1 level= 行已删除：不再产生玩家档位", RiskLevel.L0_NORMAL, decoded.levelOf(1L));
        assertTrue("但同文本里的 v2 entity 行仍生效", decoded.entityLevels().containsKey(new EntityKey("a", "100")));
        assertEquals(Set.of(Feature.MAIL), decoded.disabledFeatures());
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

    @Test
    public void entityLevelsRoundTrip() {
        RiskSnapshot snapshot = new RiskSnapshot(Set.of(), RiskWhitelist.EMPTY, Map.of(
                new EntityKey("a", "9001"), RiskLevel.L4_CHALLENGE,
                new EntityKey("d", "device-1"), RiskLevel.L2_THROTTLE,
                new EntityKey("u", "7"), RiskLevel.L3_RESTRICT_FEATURE));

        RiskSnapshot decoded = RiskSnapshotCodec.decode(RiskSnapshotCodec.encode(snapshot));

        assertEquals(snapshot.entityLevels(), decoded.entityLevels());
        assertEquals(RiskLevel.L4_CHALLENGE, decoded.levelOf("a", "9001"));
        assertEquals(RiskLevel.L0_NORMAL, decoded.levelOf("a", "unknown"));
        assertEquals(RiskLevel.L3_RESTRICT_FEATURE, decoded.levelOf(7L));
    }
}
