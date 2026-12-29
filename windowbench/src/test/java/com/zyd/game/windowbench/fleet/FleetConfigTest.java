package com.zyd.game.windowbench.fleet;

import com.zyd.game.windowbench.fleet.script.BuiltinScripts;
import org.junit.Test;

import java.time.Duration;

import static com.zyd.game.windowbench.Throws.assertThrows;
import static org.junit.Assert.*;

/**
 * 舰队配置的回归。
 * <p>
 * 重点不是"字段能读出来"，而是<b>坏配置必须在开跑之前就报错</b>。
 * 反例很危险：{@code players="0"} 或 {@code durationSeconds="0"} 会产出一份
 * "0 吞吐、0 失败、100% 成功"的漂亮报告 —— 这种假绿比直接报错危险得多，
 * 因为它会被当成一次有效测试记进历史表。
 */
public class FleetConfigTest {

    static {
        // 注册表在 fleet、脚本实现住在 fleet.script —— 装脚本这一步是显式的，
        // 用例在调 FleetConfig.load* / Scripts.* 之前必须先装（见 BuiltinScripts）。
        BuiltinScripts.install();
    }

    /**
     * 默认配置文件（{@code windowbench/fleet.xml}）必须能加载，且脚本名必须存在。
     * <p>
     * 这条也是"仓库里那份配置没有腐化"的守护测试：改了脚本名却忘了改配置，会在这里失败。
     * <p>
     * 默认目标刻意全是 {@code auto}（host/port/zoneId）：抄 {@code msWorkspaceConfig.xml}
     * 就会漂移，而抄错 zoneId 的表现是"连上了但登录被业务拒绝" ——
     * 和"服务端撑不住"完全一样（见 {@link ZoneResolver} 的类注释）。
     */
    @Test
    public void shouldLoadDefaultFleetXml() {
        FleetConfig config = FleetConfig.loadDefault();
        assertEquals("local-server", config.name());
        assertEquals("websocket", config.transport());
        assertTrue("默认 host 应从 msWorkspaceConfig.xml 推导", config.isHostAuto());
        assertTrue("默认 port 应从 msWorkspaceConfig.xml 推导", config.isPortAuto());
        assertTrue("默认 zoneId 应从 resource 库推导", config.isZoneIdAuto());
        assertEquals("/ws", config.path());
        assertTrue("默认玩家数应为正", config.players() > 0);
        assertTrue("默认时长应为正", config.duration().toSeconds() > 0);
        assertTrue("默认脚本必须已注册: " + config.script(),
                Scripts.names().contains(config.script()));
    }

    /**
     * {@code auto} 的解析与覆盖。
     * <p>
     * 三件事必须成立，否则"不再手工抄地址"这条链就断了：
     * <ol>
     *   <li>{@code auto} 被识别成"待解析"，而不是当成 0/非法值当场拒绝；</li>
     *   <li>大小写不敏感（配置里写 {@code AUTO} 也算）；</li>
     *   <li>显式值能覆盖 {@code auto} —— 连替身服务器与连远程服全靠这一条，
     *       替身服务器的端口是随机分配的，永远不可能写进配置文件。</li>
     * </ol>
     */
    @Test
    public void autoTargetMustBeResolvableAndOverridable() throws Exception {
        FleetConfig config = parseBare("<gateway transport=\"websocket\" host=\"AUTO\" port=\"auto\"/>"
                + "<login zoneId=\"Auto\"/><run players=\"1\" script=\"idle\"/>");
        assertTrue("host=\"AUTO\" 应识别为 auto", config.isHostAuto());
        assertTrue("port=\"auto\" 应识别为 auto", config.isPortAuto());
        assertTrue("zoneId=\"Auto\" 应识别为 auto", config.isZoneIdAuto());

        config.withTarget("10.0.0.5", 9100, "/ws").withZoneId(18);
        assertFalse("显式 host 必须覆盖 auto", config.isHostAuto());
        assertFalse("显式 port 必须覆盖 auto", config.isPortAuto());
        assertFalse("显式 zoneId 必须覆盖 auto", config.isZoneIdAuto());
        assertEquals("ws://10.0.0.5:9100/ws", config.targetUri());
        assertEquals(18, config.zoneId());
    }

    /**
     * 用临时 XML 验证各条校验规则。写成"文件"而不是"构造对象"，
     * 是因为校验逻辑就在解析路径上 —— 只测 setter 测不到它。
     */
    @Test
    public void shouldRejectInvalidValuesFromXml() throws Exception {
        assertParseFails("<run players=\"0\" script=\"idle\"/>", "players");
        assertParseFails("<run players=\"1\" script=\"idle\" durationSeconds=\"0\"/>", "durationSeconds");
        assertParseFails("<run players=\"1\" script=\"idle\" iterationsPerPlayer=\"-1\"/>", "iterationsPerPlayer");
        assertParseFails("<run players=\"1\" script=\"no-such-script\"/>", "script");

        // gateway 的用例不能用"带默认 gateway 的外壳"，否则出现两个 <gateway>，
        // 触发的会是"重复元素"这条规则，测不到 port/path 的校验。
        assertParseFailsBare("<gateway port=\"0\"/>", "port");
        assertParseFailsBare("<gateway port=\"70000\"/>", "port");
        assertParseFailsBare("<gateway path=\"ws\"/>", "path");
    }

    /**
     * 同一个元素出现两次必须报错。
     * <p>
     * 静默忽略第二个是很危险的：用户改配置时习惯"再写一段覆盖一下"，
     * 结果被忽略的那段看起来生效了其实没有，排查起来毫无线索。
     */
    @Test
    public void shouldRejectDuplicateElements() throws Exception {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> parse("<run players=\"1\" script=\"idle\"/><run players=\"2\" script=\"idle\"/>"));
        assertTrue("错误里要指出是哪个元素重复: " + e.getMessage(), e.getMessage().contains("run"));
    }

    /**
     * 数值字段写了非数字必须报错，且错误里要带上是哪个字段 ——
     * 只说"解析失败"会让人在十几个属性里一个个试。
     */
    @Test
    public void shouldReportWhichAttributeIsMalformed() throws Exception {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> parse("<run players=\"abc\" script=\"idle\"/>"));
        assertTrue("错误里要指出字段名: " + e.getMessage(), e.getMessage().contains("players"));
        assertTrue("错误里要带上原值: " + e.getMessage(), e.getMessage().contains("abc"));
    }

    /**
     * 布尔字段只接受 true/false（避免 "1"/"yes" 这类各自解释的写法）。
     */
    @Test
    public void shouldRejectNonBooleanFlag() throws Exception {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> parse("<run players=\"1\" script=\"idle\" reconnect=\"yes\"/>"));
        assertTrue("错误里要指出字段名与允许值: " + e.getMessage(), e.getMessage().contains("reconnect"));
    }

    /**
     * 根元素写错要立刻报错（而不是当成"没有 gateway 节点"继续跑）。
     */
    @Test
    public void shouldRejectWrongRootElement() throws Exception {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> parseDocument("<scenario></scenario>"));
        assertTrue("错误里要指出期望的根元素: " + e.getMessage(), e.getMessage().contains("fleet"));
    }

    /**
     * 覆盖入口必须真的生效：命令行与场景编排都靠它做逐档位试跑，
     * 免得为每一个玩家数改一次 XML 文件。
     */
    @Test
    public void overridesShouldTakeEffect() {
        FleetConfig config = FleetConfig.loadDefault()
                .withPlayers(37)
                .withScript("idle")
                .withDuration(Duration.ofSeconds(7))
                .withLoginStaggerMs(3)
                .withThinkTimeMs(11)
                .withZoneId(2002)
                .withAccountPrefix("loadtest")
                .withTarget("10.0.0.5", 12345, "/ws");
        assertEquals(37, config.players());
        assertEquals("idle", config.script());
        assertEquals(7, config.duration().toSeconds());
        assertEquals(3, config.loginStaggerMs());
        assertEquals(11, config.thinkTimeMs());
        assertEquals(2002, config.zoneId());
        assertEquals("ws://10.0.0.5:12345/ws", config.targetUri());
        assertTrue(config.accountOf(7, "abc").startsWith("loadtest-abc-"));
    }

    /**
     * 账号名必须<b>带序号且固定宽度</b>，并且不同运行戳必须不同。
     * <p>
     * 为什么这件事要测：账号重名会被服务端当成"同一账号重复登录"而拒绝，
     * 表现是"登录全是失败"，但压测端看起来一切正常 —— 会被误读成服务端承载不够。
     */
    @Test
    public void accountNamesMustBeUniqueAndSortable() {
        FleetConfig config = FleetConfig.loadDefault();
        String first = config.accountOf(1, "r1");
        String second = config.accountOf(2, "r1");
        assertTrue("不同序号必须不同", !first.equals(second));
        assertTrue("同一序号不同运行戳必须不同", !first.equals(config.accountOf(1, "r2")));
        assertEquals("宽度固定才能按字典序排:", first.length(), config.accountOf(999999, "r1").length());
    }

    /**
     * 目标地址解析：正常地址能解析，坏地址要给出"期望格式"的提示。
     */
    @Test
    public void shouldParseTargetUriWithClearErrors() {
        assertEquals("127.0.0.1",
                com.zyd.game.windowbench.client.TransportSelector
                        .parseUri("ws://127.0.0.1:9100/ws").getHost());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> com.zyd.game.windowbench.client.TransportSelector.parseUri("not a uri"));
        assertTrue("错误里要给出期望格式: " + e.getMessage(),
                e.getMessage().contains("ws://") || e.getMessage().contains("主机名"));

        assertThrows(IllegalArgumentException.class,
                () -> com.zyd.game.windowbench.client.TransportSelector.parseUri(""));
    }

    /**
     * 不认识的载体名要立刻报错并列出可选值 —— 而不是让上层拿到 null 之后空指针。
     */
    @Test
    public void shouldRejectUnknownTransport() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> com.zyd.game.windowbench.client.TransportSelector.create(
                        "carrier-pigeon", java.net.URI.create("ws://127.0.0.1:1/ws"), 1));
        assertTrue("错误里要列出可选值: " + e.getMessage(),
                e.getMessage().contains("websocket"));
    }

    /**
     * 不认识的脚本名要报错，并列出可用的脚本。
     */
    @Test
    public void shouldRejectUnknownScriptWithCatalog() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Scripts.byName("no-such-script"));
        assertTrue("错误里要列出可用脚本: " + e.getMessage(), e.getMessage().contains("idle"));
        assertTrue("内置脚本 idle 应在目录里", Scripts.catalog().containsKey("idle"));
    }

    /**
     * 脚本必须按名字能取到，且能跑（描述不能为空，报告里要用）。
     */
    @Test
    public void catalogShouldDescribeEveryScript() {
        for (String name : Scripts.names()) {
            PlayerScript script = Scripts.byName(name);
            assertEquals(name, script.name());
            assertFalse("脚本 " + name + " 必须有描述", script.description().isBlank());
        }
    }

    /**
     * 爬坡段默认是 auto（= 登录错峰 × 玩家数）。
     * <p>
     * 为什么默认取 auto 而不是 0：那一刻是"最后一个玩家<b>有机会</b>开始登录"的时刻，
     * 也就是启动段在配置意义上的终点。默认 0 的话稳态窗口又会把整段登录爬坡算进去 ——
     * 那正是分段要修掉的口径。
     */
    @Test
    public void rampUpDefaultsToStaggerTimesPlayers() {
        FleetConfig config = FleetConfig.loadDefault().withPlayers(100).withLoginStaggerMs(100);
        assertEquals("auto 应等于错峰 × 玩家数", 10_000L, config.rampUp().toMillis());
        assertFalse("默认不是显式配置的", config.isRampUpExplicit());
    }

    /**
     * 显式 {@code rampUpSeconds="0"} 与"auto 恰好为 0"是两件事，必须能区分。
     * <p>
     * 区分不了会怎样：两种配置在报告里都显示"爬坡段 0 ms"，而前者是<b>故意不分段</b>
     * （读数时要知道稳态窗口里含登录爬坡），后者是<b>分段了、只是很短</b>。
     * 这是"同一串数字、两种含义"，正是最容易读错的那类。
     */
    @Test
    public void explicitZeroRampUpIsDistinguishableFromAuto() throws Exception {
        FleetConfig pinned = parse("<login zoneId=\"1001\"/><run players=\"10\" script=\"idle\""
                + " loginStaggerMs=\"100\" rampUpSeconds=\"0\"/>");
        assertEquals(0L, pinned.rampUp().toMillis());
        assertTrue("显式 0 必须被标记成显式", pinned.isRampUpExplicit());

        FleetConfig explicit = parse("<login zoneId=\"1001\"/><run players=\"10\" script=\"idle\""
                + " loginStaggerMs=\"100\" rampUpSeconds=\"7\"/>");
        assertEquals("显式值要覆盖 auto 推导", 7_000L, explicit.rampUp().toMillis());
        assertTrue(explicit.isRampUpExplicit());
    }

    /**
     * 负数爬坡段要在开跑之前就报错 —— 否则会得到一个负长度的窗口，
     * 表现是"稳态窗口起点在启动之前"，而报告上只是数字看着有点怪。
     */
    @Test
    public void negativeRampUpIsRejected() throws Exception {
        assertParseFails("<run players=\"10\" script=\"idle\" rampUpSeconds=\"-1\"/>", "rampUpSeconds");
    }

    // ---- 辅助 ----

    private static void assertParseFails(String fragment, String expectedKeyword) throws Exception {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> parse(fragment));
        assertTrue("错误里应包含 '" + expectedKeyword + "'，实际: " + e.getMessage(),
                e.getMessage().contains(expectedKeyword));
    }

    /**
     * 不带任何默认元素的外壳：用于测试 {@code <gateway>} 这类"外壳里本来就有"的元素。
     */
    private static void assertParseFailsBare(String fragment, String expectedKeyword) throws Exception {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> parseBare(fragment));
        assertTrue("错误里应包含 '" + expectedKeyword + "'，实际: " + e.getMessage(),
                e.getMessage().contains(expectedKeyword));
    }

    /**
     * 把一段片段写入一个带默认元素的最小合法配置里解析。
     */
    private static FleetConfig parse(String fragment) throws Exception {
        return writeAndLoad("<?xml version=\"1.0\" encoding=\"UTF-8\"?><fleet name=\"t\">"
                + "<gateway transport=\"websocket\" host=\"127.0.0.1\" port=\"9100\" path=\"/ws\"/>"
                + fragment + "</fleet>");
    }

    /**
     * 外壳里<b>不</b>预置任何元素 —— 测 {@code <gateway>} 自身的属性时用，否则会出现两个 gateway。
     */
    private static FleetConfig parseBare(String fragment) throws Exception {
        return writeAndLoad("<?xml version=\"1.0\" encoding=\"UTF-8\"?><fleet name=\"t\">"
                + fragment + "</fleet>");
    }

    /**
     * 直接解析一整份文档（测根元素等结构性规则时用）。
     */
    private static FleetConfig parseDocument(String xml) throws Exception {
        return writeAndLoad(xml);
    }

    private static FleetConfig writeAndLoad(String xml) throws Exception {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("fleet-config-test", ".xml");
        try {
            java.nio.file.Files.writeString(file, xml, java.nio.charset.StandardCharsets.UTF_8);
            return FleetConfig.load(file);
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }
}
