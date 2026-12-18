package com.zyd.game.loginserver.ip;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.zyd.game.risk.IpRangeKind;
import com.zyd.game.risk.RiskLevel;

/** 号段文件加载、保留段兜底与 fail-open。 */
public class IpRiskServiceTest {

    private final List<String> warnings = new ArrayList<>();

    private IpRiskService load(boolean enabled, String file, Map<String, String> levels) {
        return IpRiskService.load(enabled, file, levels, warnings::add);
    }

    @Test
    public void disabledAlwaysClean() {
        IpRiskService service = load(false, null, Map.of());
        assertFalse(service.enabled());
        assertEquals(RiskLevel.L0_NORMAL, service.evaluate("203.0.113.7").level());
    }

    @Test
    public void builtInReservedRangesAlwaysApply() throws Exception {
        IpRiskService service = load(true, null, Map.of());
        // 没有文件时给一条告警，但仍然识别保留段。
        assertEquals(IpRangeKind.RESERVED, service.evaluate("192.168.1.10").kind());
        assertEquals(IpRangeKind.PUBLIC, service.evaluate("8.8.8.8").kind());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("未配置")));
    }

    @Test
    public void readsRangeFileAndAppliesPolicy() throws Exception {
        Path file = Files.createTempFile("ip-ranges", ".txt");
        try {
            Files.writeString(file, String.join("\n",
                    "# 注释行",
                    "",
                    "203.0.113.0/24,PROXY,tor-exit",
                    "52.0.0.0/8,DATACENTER,aws",
                    "不是地址",
                    "10.0.0.0/8"), StandardCharsets.UTF_8);
            IpRiskService service = load(true, file.toString(), Map.of());

            assertTrue(service.evaluate("203.0.113.9").requiresChallenge());
            assertEquals("tor-exit", service.evaluate("203.0.113.9").label());
            assertEquals(RiskLevel.L1_OBSERVE, service.evaluate("52.1.2.3").level());
            assertEquals(1L, warnings.stream().filter(w -> w.contains("非法")).count(),
                    "非法行被忽略并告警");
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    public void levelOverrideIsMergedWithDefaults() throws Exception {
        Path file = Files.createTempFile("ip-ranges", ".txt");
        try {
            Files.writeString(file, "52.0.0.0/8,DATACENTER,aws\n", StandardCharsets.UTF_8);
            IpRiskService service = load(true, file.toString(), Map.of("DATACENTER", "L4_CHALLENGE"));
            assertTrue(service.evaluate("52.1.2.3").requiresChallenge());
            // 未覆盖的类别保留默认：保留段仍是观察级，不是挑战。
            assertEquals(RiskLevel.L1_OBSERVE, service.evaluate("192.168.1.1").level());
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    public void missingFileFailsOpen() {
        IpRiskService service = load(true, "不存在的文件.txt", Map.of());
        assertEquals(RiskLevel.L0_NORMAL, service.evaluate("8.8.8.8").level());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("不存在")));
    }

    @Test
    public void unknownAddressIsClean() {
        IpRiskService service = load(true, null, Map.of());
        assertEquals(RiskLevel.L0_NORMAL, service.evaluate("unknown").level());
        assertEquals(RiskLevel.L0_NORMAL, service.evaluate(null).level());
    }
}
