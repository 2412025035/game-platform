package com.zyd.game.actor.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.Test;

/**
 * 守住"写错的节点名 / 属性名 / 重复的必需节点必须启动期失败"这条约定（<b>线程池版</b>）。
 * <p>
 * <b>为什么不能照抄虚拟线程版的用例</b>：两边的失败后果不一样，池版更严重。
 * <ul>
 *   <li>虚拟线程版没有 {@code sharedWorkerPoolSize}，窗口 = 核数 × windowFactor，所以
 *       {@code windowFactor} 拼错常常自己就炸了（1 核机器上额度 &gt; 窗口 → 启动失败）；</li>
 *   <li>池版窗口 = {@code min(核数 × windowFactor, sharedWorkerPoolSize)}，多了一个<b>封顶键</b>：
 *       任一键拼错都会被另一个键吸收差异 —— 启动成功、日志干净、只是窗口更小。
 *       表现是<b>吞吐被静默限制住</b>（不报错、只是慢），比崩溃难查得多。</li>
 * </ul>
 * 所以本类额外覆盖两条池版独有的键，以及一条"把档位键写到 Common 上"的真实误用。
 * <p>
 * 反面：如果这条守卫被改成"宽容一点、只打 WARN"，那它就退化成一个没人会看的日志 ——
 * 所以这里逐条钉住"它真的会抛"。
 */
public class ActorRuntimeConfigUnknownKeyTest {

    private static String document(String children) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><ActorRuntimeConfig>"
                + children
                + "</ActorRuntimeConfig>";
    }

    private static String baseline(String commonAttrs) {
        return document("<Common " + commonAttrs + "/>"
                + "<Global maxConcurrentTasks=\"0\"/>"
                + "<Sworn maxConcurrentTasks=\"0\"/>");
    }

    private static String expectFailure(String xml) {
        try {
            ActorRuntimeConfig.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            fail("这份配置应当解析失败，但解析成功了：" + xml);
            return null;
        } catch (Exception expected) {
            return String.valueOf(expected.getMessage());
        }
    }

    @Test
    public void misspelledAttributeFailsAndSuggestsTheRealName() {
        String message = expectFailure(baseline(
                "readyQueueCapacity=\"65536\" moduleMaxConcurrentTasks=\"256\" windowFctor=\"32\""));

        assertTrue("报错必须指出是哪个属性名不认识：" + message, message.contains("windowFctor"));
        assertTrue("报错必须给出最接近的合法名：" + message, message.contains("did you mean windowFactor"));
        assertTrue("报错必须说清后果（静默回退默认值）：" + message, message.contains("静默回退默认值"));
    }

    /**
     * 池版独有：{@code sharedWorkerPoolSize} 拼错后回退默认值，窗口会被默认池大小封顶，
     * <b>既不会失败也不会 WARN</b>（因为"没超过池大小"）。这是池版最隐蔽的一类静默降级。
     */
    @Test
    public void misspelledSharedWorkerPoolSizeFails() {
        String message = expectFailure(baseline(
                "windowFactor=\"32\" sharedWorkerPoolSise=\"512\""));

        assertTrue(message, message.contains("sharedWorkerPoolSise"));
        assertTrue(message, message.contains("did you mean sharedWorkerPoolSize"));
    }

    @Test
    public void misspelledSharedWorkerQueueCapacityFails() {
        String message = expectFailure(baseline(
                "windowFactor=\"32\" sharedWorkerQueueCapacityy=\"8192\""));

        assertTrue(message, message.contains("sharedWorkerQueueCapacityy"));
        assertTrue(message, message.contains("did you mean sharedWorkerQueueCapacity"));
    }

    /**
     * 真实误用：{@code maxConcurrentTasks} 是 {@code <Global>} / {@code <Sworn>} 的键，
     * 而 {@code <Common>} 上叫 {@code moduleMaxConcurrentTasks}。名字很像，写到 {@code <Common>}
     * 上是很自然的手误 —— 以前它被静默忽略，配的人以为改了"模块额度"。
     */
    @Test
    public void profileKeyWrittenOnCommonFailsWithTheRightSuggestion() {
        String message = expectFailure(baseline(
                "windowFactor=\"32\" maxConcurrentTasks=\"256\""));

        assertTrue(message, message.contains("maxConcurrentTasks"));
        assertTrue("必须指出 Common 上那个真正的名字：" + message,
                message.contains("did you mean moduleMaxConcurrentTasks"));
    }

    @Test
    public void misspelledNodeFailsBeforeReportingMissingNode() {
        String message = expectFailure(document(
                "<Commom windowFactor=\"32\"/>"
                        + "<Global maxConcurrentTasks=\"0\"/>"
                        + "<Sworn maxConcurrentTasks=\"0\"/>"));

        assertTrue("报错必须指出是哪个节点名不认识：" + message, message.contains("Commom"));
        assertTrue("报错必须给出最接近的合法名：" + message, message.contains("did you mean Common"));
        assertFalse("不能退化成「缺节点」——那会让人去翻「我明明写了 Common」：" + message,
                message.contains("Missing node"));
    }

    @Test
    public void duplicateRequiredNodeFailsInsteadOfSilentlyUsingTheFirst() {
        String message = expectFailure(document(
                "<Common windowFactor=\"32\"/>"
                        + "<Global maxConcurrentTasks=\"0\"/>"
                        + "<Global maxConcurrentTasks=\"128\"/>"
                        + "<Sworn maxConcurrentTasks=\"0\"/>"));

        assertTrue("报错必须指名重复的节点：" + message, message.contains("Duplicate node <Global>"));
        assertTrue("报错必须说清「后一份不生效」：" + message, message.contains("不会生效"));
    }

    /**
     * {@code xmlns} / {@code xmlns:*} 是文档元数据，不是配置项：加 schema 声明不该卡住启动。
     */
    @Test
    public void namespaceDeclarationsAreNotTreatedAsUnknownKeys() throws Exception {
        ActorRuntimeConfig config = ActorRuntimeConfig.parse(new ByteArrayInputStream(
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<ActorRuntimeConfig xmlns=\"urn:actor-runtime\""
                        + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">"
                        + "<Common windowFactor=\"32\"/>"
                        + "<Global maxConcurrentTasks=\"0\"/>"
                        + "<Sworn maxConcurrentTasks=\"0\"/>"
                        + "</ActorRuntimeConfig>").getBytes(StandardCharsets.UTF_8)));

        assertEquals(32, config.windowFactor());
    }

    @Test
    public void misspelledProfileAttributeFails() {
        String message = expectFailure(document(
                "<Common windowFactor=\"32\"/>"
                        + "<Global maxConcurrentTasks=\"0\" mailboxCapacityy=\"2048\"/>"
                        + "<Sworn maxConcurrentTasks=\"0\"/>"));

        assertTrue(message, message.contains("mailboxCapacityy"));
        assertTrue(message, message.contains("did you mean mailboxCapacity"));
    }

    @Test
    public void unknownAttributeWithoutCloseMatchDoesNotGuess() {
        String message = expectFailure(baseline("windowFactor=\"32\" totallyDifferent=\"1\""));

        assertTrue(message, message.contains("totallyDifferent"));
        assertFalse("没有足够接近的名字时不要给误导性的 did you mean：" + message,
                message.contains("did you mean"));
    }

    @Test
    public void rootAttributesAreRejected() {
        String message = expectFailure("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<ActorRuntimeConfig version=\"2\">"
                + "<Common windowFactor=\"32\"/>"
                + "<Global maxConcurrentTasks=\"0\"/>"
                + "<Sworn maxConcurrentTasks=\"0\"/>"
                + "</ActorRuntimeConfig>");

        assertTrue(message, message.contains("version"));
        assertTrue(message, message.contains("ActorRuntimeConfig"));
    }

    /**
     * 报错文本必须<b>逐字确定</b>。
     * <p>
     * 白名单用的是 {@code Set.of(...)}，它的迭代顺序<b>每个 JVM 启动都不同</b>
     * （不可变集合内部有一个每进程随机的 salt）。所以「known=[...]」这段列表与
     * 「did you mean X」里的 X 都可能随运行次数变化 —— 后果是：
     * <ul>
     *   <li>拿两次启动的日志做 diff 会看到"配置变了"，而其实只是集合顺序变了；</li>
     *   <li>任何断言完整报错文本的用例会<b>偶发失败</b>，且只在某些 JVM 上失败，极难复现。</li>
     * </ul>
     * <b>注意这条用例的牙齿在哪</b>：同一进程内 {@code Set.of} 的迭代顺序是固定的，
     * 所以"解析两次比对"其实抓不到"排序被删掉"。真正起作用的是下面那句
     * 「known 必须按字典序」—— 而且必须挑元素多的节点（{@code <Global>} 有 14 个键，
     * 乱序恰好等于字典序的概率可以忽略；若用只有 5 个键的 {@code <Common>}，有 1/120 概率蒙对）。
     */
    @Test
    public void errorMessageIsDeterministic() {
        String bad = document(
                "<Common windowFactor=\"32\"/>"
                        + "<Global maxConcurrentTasks=\"0\" mailboxCapacityy=\"2048\"/>"
                        + "<Sworn maxConcurrentTasks=\"0\"/>");

        String first = expectFailure(bad);
        String second = expectFailure(bad);

        assertEquals("同一份错误配置两次解析必须给出逐字相同的报错", first, second);
        String expectedKnown = "known="
                + new TreeSet<>(ActorRuntimeConfigParser.ALLOWED_ATTRIBUTES.get("Global"));
        assertTrue("known 列表必须按字典序排列，实际报错：" + first, first.contains(expectedKnown));
    }

    /**
     * 多个 {@code <Module>} 是<b>正常</b>写法（按模块覆盖），不能被"重复节点"那条规则误伤。
     */
    @Test
    public void multipleModuleOverridesAreStillAllowed() throws Exception {
        ActorRuntimeConfig config = ActorRuntimeConfig.parse(new ByteArrayInputStream(document(
                "<Common windowFactor=\"32\"/>"
                        + "<Global maxConcurrentTasks=\"0\"/>"
                        + "<Sworn maxConcurrentTasks=\"0\"/>"
                        + "<Module name=\"m_one\" maxConcurrentTasks=\"7\"/>"
                        + "<Module name=\"m_two\" maxConcurrentTasks=\"9\"/>")
                .getBytes(StandardCharsets.UTF_8)));

        Map<String, Integer> expected = new LinkedHashMap<>();
        expected.put("m_one", 7);
        expected.put("m_two", 9);
        assertEquals(expected, config.modulePermitOverrides());
    }

    /**
     * 白名单冻结：属性表一旦变化，必须有人显式改这份期望值。
     * <p>
     * <b>与虚拟线程版的差异只允许是 {@code Common} 上的两个键</b>
     * （{@code sharedWorkerPoolSize} / {@code sharedWorkerQueueCapacity}）——
     * 这两条是池版独有的语义：池大小既是工作线程数，也是并发窗口的封顶值。
     * 多登记一个没人读的键等于给"配了没用"开口子，少登记一个会让合法配置启动失败。
     */
    @Test
    public void allowedAttributeTableIsFrozen() {
        Map<String, Set<String>> expected = new LinkedHashMap<>();
        expected.put("ActorRuntimeConfig", Set.of());
        expected.put("Common", Set.of(
                "readyQueueCapacity",
                "moduleMaxConcurrentTasks",
                "windowFactor",
                "sharedWorkerPoolSize",
                "sharedWorkerQueueCapacity"));
        Set<String> profile = Set.of(
                "maxConcurrentTasks",
                "windowFactor",
                "minWindowFactor",
                "maxMessagesPerSchedule",
                "mailboxCapacity",
                "lifecycle",
                "mailboxRecyclerCheckMs",
                "recycleTrigger",
                "recycleCountTriggerThreshold",
                "recycleCountTriggerMinGrowth",
                "recycleCountTriggerCooldownMs",
                "recyclePressurePermitUsagePercent",
                "recyclePressureReadyQueueUsagePercent",
                "recyclePressureTriggerCooldownMs");
        expected.put("Global", profile);
        expected.put("Sworn", profile);
        expected.put("Module", Set.of("name", "maxConcurrentTasks"));

        Map<String, Set<String>> actual = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : ActorRuntimeConfigParser.ALLOWED_ATTRIBUTES.entrySet()) {
            actual.put(entry.getKey(), new TreeSet<>(entry.getValue()));
        }
        Map<String, Set<String>> normalizedExpected = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : expected.entrySet()) {
            normalizedExpected.put(entry.getKey(), new TreeSet<>(entry.getValue()));
        }
        assertEquals(normalizedExpected, actual);
    }
}
