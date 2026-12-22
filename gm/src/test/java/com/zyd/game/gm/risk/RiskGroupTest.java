package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** {@link RiskGroup} 的归一化与校验（分组名会进 SQL 条件，必须严格）。 */
class RiskGroupTest {

    @Test
    void blankIsDefault() {
        assertSame(RiskGroup.DEFAULT, RiskGroup.of(null));
        assertSame(RiskGroup.DEFAULT, RiskGroup.of("  "));
        assertEquals("default", new RiskGroup("  ").name());
    }

    @Test
    void trimsAndKeepsSafeNames() {
        assertEquals("canary-a", RiskGroup.of("  canary-a  ").name());
        assertEquals("v1.2_beta", new RiskGroup("v1.2_beta").name());
    }

    @Test
    void rejectsUnsafeNames() {
        assertThrows(IllegalArgumentException.class, () -> new RiskGroup("a:b"));
        assertThrows(IllegalArgumentException.class, () -> new RiskGroup("a b"));
        assertThrows(IllegalArgumentException.class, () -> new RiskGroup("x' OR 1=1"));
        assertThrows(IllegalArgumentException.class, () -> new RiskGroup("a".repeat(33)));
    }
}
