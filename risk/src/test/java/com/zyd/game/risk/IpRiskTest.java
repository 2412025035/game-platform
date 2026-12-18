package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Test;

/** IP 解析、最长前缀匹配与策略换算。 */
public class IpRiskTest {

    @Test
    public void parsesPlainAndMappedIpv4() {
        assertEquals(Long.valueOf(0x01020304L), IpAddress.parseIpv4("1.2.3.4"));
        assertEquals(Long.valueOf(0x01020304L), IpAddress.parseIpv4(" ::ffff:1.2.3.4 "));
        assertEquals(Long.valueOf(0xFFFFFFFFL), IpAddress.parseIpv4("255.255.255.255"));
        assertEquals(Long.valueOf(0L), IpAddress.parseIpv4("0.0.0.0"));
    }

    @Test
    public void rejectsMalformedAddresses() {
        assertNull(IpAddress.parseIpv4(null));
        assertNull(IpAddress.parseIpv4("unknown"));
        assertNull(IpAddress.parseIpv4("1.2.3"));
        assertNull(IpAddress.parseIpv4("1.2.3.256"));
        assertNull(IpAddress.parseIpv4("1.2.3.4.5"));
        assertNull(IpAddress.parseIpv4("::1"));
        assertNull(IpAddress.parseIpv4("a.b.c.d"));
    }

    @Test
    public void maskClearsHostBits() {
        IpRange range = IpRange.parse("10.1.2.3/8", IpRangeKind.RESERVED, "private");
        assertEquals(0x0A000000L, range.network());
        assertTrue(range.contains("10.99.0.1"));
        assertFalse(range.contains("11.0.0.1"));
    }

    @Test
    public void slashThirtyTwoByDefault() {
        IpRange range = IpRange.parse("8.8.8.8", IpRangeKind.DATACENTER, "dns");
        assertTrue(range.contains("8.8.8.8"));
        assertFalse(range.contains("8.8.8.9"));
        assertEquals(0, range.hostBits());
    }

    @Test
    public void longestPrefixWinsRegardlessOfOrder() {
        IpRanges a = new IpRanges(List.of(
                IpRange.parse("0.0.0.0/0", IpRangeKind.PUBLIC, "all"),
                IpRange.parse("52.0.0.0/8", IpRangeKind.DATACENTER, "aws"),
                IpRange.parse("52.1.0.0/16", IpRangeKind.PROXY, "proxy-52.1")));
        IpRanges b = new IpRanges(List.of(
                IpRange.parse("52.1.0.0/16", IpRangeKind.PROXY, "proxy-52.1"),
                IpRange.parse("52.0.0.0/8", IpRangeKind.DATACENTER, "aws"),
                IpRange.parse("0.0.0.0/0", IpRangeKind.PUBLIC, "all")));
        assertEquals(IpRangeKind.PROXY, a.kindOf("52.1.9.9"));
        assertEquals(IpRangeKind.PROXY, b.kindOf("52.1.9.9"));
        assertEquals(IpRangeKind.DATACENTER, a.kindOf("52.2.9.9"));
        assertEquals(IpRangeKind.PUBLIC, a.kindOf("1.1.1.1"));
    }

    @Test
    public void unparsableAddressIsPublic() {
        IpRanges ranges = new IpRanges(List.of(IpRange.parse("0.0.0.0/0", IpRangeKind.DATACENTER, "all")));
        assertEquals(IpRangeKind.PUBLIC, ranges.kindOf("unknown"));
        assertEquals(IpRangeKind.PUBLIC, IpRanges.EMPTY.kindOf("10.0.0.1"));
    }

    @Test
    public void policyMapsKindToLevel() {
        IpRanges ranges = new IpRanges(List.of(
                IpRange.parse("203.0.113.0/24", IpRangeKind.PROXY, "tor"),
                IpRange.parse("52.0.0.0/8", IpRangeKind.DATACENTER, "aws")));
        IpRiskPolicy policy = IpRiskPolicy.DEFAULT;

        IpRisk proxy = policy.evaluate(ranges, "203.0.113.7");
        assertEquals(IpRangeKind.PROXY, proxy.kind());
        assertTrue(proxy.requiresChallenge());
        assertEquals("tor", proxy.label());

        IpRisk datacenter = policy.evaluate(ranges, "52.1.1.1");
        assertEquals(RiskLevel.L1_OBSERVE, datacenter.level());
        assertFalse(datacenter.requiresChallenge());

        IpRisk clean = policy.evaluate(ranges, "8.8.4.4");
        assertEquals(RiskLevel.L0_NORMAL, clean.level());
        assertEquals(IpRisk.clean(), policy.evaluate(ranges, ""));
    }

    @Test
    public void customPolicyCanBeStricter() {
        IpRiskPolicy strict = new IpRiskPolicy(Map.of(IpRangeKind.DATACENTER, RiskLevel.L4_CHALLENGE));
        IpRanges ranges = new IpRanges(List.of(IpRange.parse("52.0.0.0/8", IpRangeKind.DATACENTER, "aws")));
        assertTrue(strict.evaluate(ranges, "52.1.1.1").requiresChallenge());
        assertEquals(RiskLevel.L0_NORMAL, strict.levelOf(IpRangeKind.PROXY));
    }

    @Test
    public void invalidCidrIsRejected() {
        try {
            IpRange.parse("300.1.1.1/8", IpRangeKind.PUBLIC, "");
            throw new AssertionError("应当抛异常");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        try {
            IpRange.parse("10.0.0.0/33", IpRangeKind.PUBLIC, "");
            throw new AssertionError("应当抛异常");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }
}
