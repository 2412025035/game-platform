package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import java.util.List;

import org.junit.Test;

/**
 * {@link RiskEntitySignal} 的编解码：格式只有一份定义，两端必须逐字段一致。
 * 平台未上线：解码是严格的，没有旧格式兼容。
 */
public class RiskEntitySignalTest {

    private static RiskEntitySignal signal(String src, long window) {
        return new RiskEntitySignal("u", "1001", src, window, 3, 5, 40, 2, 15, 18, "TRUSTED");
    }

    @Test(expected = IllegalArgumentException.class)
    public void negativeCountsAreRejected() {
        new RiskEntitySignal("u", "1", "gs", 1L, -1, 0, 0, 0, 0, -1, "BASIC");
    }

    @Test(expected = IllegalArgumentException.class)
    public void blankTypeIsRejected() {
        RiskEntitySignal.key("", "1", "gs");
    }

    @Test(expected = IllegalArgumentException.class)
    public void blankIdIsRejected() {
        RiskEntitySignal.key("u", " ", "gs");
    }

    @Test(expected = IllegalArgumentException.class)
    public void nonPositiveWindowIsRejected() {
        signal("gs", 0L);
    }

    @Test
    public void encodeDecodeRoundTripsEveryField() {
        RiskEntitySignal original = signal("gs", 1_700_000_000_000L);
        assertEquals(original, RiskEntitySignal.decode("u", "1001", "gs", original.encode()));
    }

    @Test
    public void keyHasProductTypeIdAndSource() {
        assertEquals("rs:default:sig:d:abc:gs", RiskEntitySignal.key("d", "abc", "gs"));
        assertEquals("rs:mygame:sig:d:abc:gs", RiskEntitySignal.key("mygame", "d", "abc", "gs"));
        assertEquals("rs:default:sig:u:1001:ls", signal("ls", 1L).key());
    }

    @Test
    public void productNameIsValidated() {
        assertThrows(IllegalArgumentException.class,
                () -> RiskEntitySignal.key("My Game", "u", "1", "gs"));
        // 空产品名回落到默认值。
        assertEquals("rs:default:sig:u:1:gs", RiskEntitySignal.key(null, "u", "1", "gs"));
    }

    @Test
    public void fromKeyValueRejectsForeignAndBrokenKeys() {
        assertNull(RiskEntitySignal.fromKeyValue("other:key", signal("gs", 1L).encode()));
        assertNull(RiskEntitySignal.fromKeyValue("rs:default:sig:nocolon", signal("gs", 1L).encode()));
        assertNull(RiskEntitySignal.fromKeyValue("rs:default:sig:u:", signal("gs", 1L).encode()));
        // 没有来源段的键：不是合法格式。
        assertNull(RiskEntitySignal.fromKeyValue("rs:default:sig:u:1001", signal("gs", 1L).encode()));
        // 没有产品段的老键：不是合法格式。
        assertNull(RiskEntitySignal.fromKeyValue("rs:sig:u:1001:gs", signal("gs", 1L).encode()));
        // 值是垃圾字段：不能当成某个默认实体。
        assertNull(RiskEntitySignal.fromKeyValue("rs:default:sig:u:1001:gs", "garbage-without-equals"));
    }

    @Test
    public void decodeIsStrictAboutMissingAndUnknownFields() {
        assertThrows(IllegalArgumentException.class,
                () -> RiskEntitySignal.decode("u", "1", "gs", "throttled=7"));
        assertThrows(IllegalArgumentException.class,
                () -> RiskEntitySignal.decode("u", "1", "gs", signal("gs", 1L).encode() + " future=9"));
        assertThrows(IllegalArgumentException.class,
                () -> RiskEntitySignal.decode("u", "1", "gs",
                        signal("gs", 1L).encode().replace("throttled=40", "throttled=x")));
    }

    @Test
    public void keyAndValueCarrySourceAndWindow() {
        RiskEntitySignal original = signal("gs", 1_700_000_000_000L);
        RiskEntitySignal decoded = RiskEntitySignal.fromKeyValue(original.key(), original.encode());
        assertEquals(original, decoded);
        assertEquals("gs", decoded.src());
        assertEquals(1_700_000_000_000L, decoded.windowMs());
    }

    @Test
    public void mergeTakesMaxCountsMinIntervalAndStrongestTrust() {
        RiskEntitySignal game = new RiskEntitySignal("u", "1", "gs", 100L, 0, 0, 40, 2, 3, 25, "BASIC");
        RiskEntitySignal login = new RiskEntitySignal("u", "1", "ls", 100L, 0, 5, 10, 0, 0, -1, "TRUSTED");
        RiskEntitySignal merged = RiskEntitySignal.merge(List.of(game, login));
        assertEquals(40L, merged.throttleHits());
        assertEquals(5L, merged.loginFailures());
        assertEquals(2L, merged.gateRejects());
        assertEquals(3, merged.maxRepeat());
        // 有样本优先：取最小值而不是 -1。
        assertEquals(25L, merged.minIntervalMs());
        assertEquals("TRUSTED", merged.trustTier());
        assertEquals("merged", merged.src());
    }

    @Test
    public void mergeDropsStaleWindow() {
        RiskEntitySignal newer = new RiskEntitySignal("u", "1", "gs", 200L, 0, 0, 40, 0, 0, -1, "BASIC");
        RiskEntitySignal late = new RiskEntitySignal("u", "1", "ls", 100L, 9, 9, 9, 9, 9, 1, "TRUSTED");
        RiskEntitySignal merged = RiskEntitySignal.merge(List.of(newer, late));
        // 迟到的写入不能覆盖更新的证据。
        assertEquals(40L, merged.throttleHits());
        assertEquals(0L, merged.loginFailures());
        assertEquals("BASIC", merged.trustTier());
    }

    @Test
    public void mergeOfEmptyListIsNullAndMixedEntitiesAreRejected() {
        assertNull(RiskEntitySignal.merge(List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> RiskEntitySignal.merge(List.of(
                        new RiskEntitySignal("u", "1", "gs", 1L, 0, 0, 0, 0, 0, -1, "BASIC"),
                        new RiskEntitySignal("u", "2", "ls", 1L, 0, 0, 0, 0, 0, -1, "BASIC"))));
    }

    @Test
    public void singleSourceMergeKeepsItsName() {
        RiskEntitySignal only = new RiskEntitySignal("u", "1", "gs", 50L, 1, 0, 0, 0, 0, -1, "BASIC");
        assertEquals("gs", RiskEntitySignal.merge(List.of(only)).src());
    }

    @Test(expected = IllegalArgumentException.class)
    public void malformedSourceIsRejected() {
        RiskEntitySignal.key("u", "1", "GS!");
    }
}
