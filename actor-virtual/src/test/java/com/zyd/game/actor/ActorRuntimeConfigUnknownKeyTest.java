package com.zyd.game.actor;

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
 * 守住"写错的节点名 / 属性名 / 重复的必需节点必须启动期失败"这条约定。
 * <p>
 * <b>为什么这一类必须失败，而不能像未知枚举名那样回退 + WARN</b>：DOM 的
 * {@code getAttribute("windowFactor")} 对不存在的键返回<b>空串</b>，解析器把空串读成"没配"
 * 并回退默认值。于是 {@code windowFctor="384"} 的结果是"文件里写着 384、引擎用着默认值"，
 * 而<b>日志里没有任何一行</b>能区分"故意不配"与"名字拼错"。
 * 症状要等很久才在别处出现（窗口按默认倍数推导 → 1 核机器上额度超过窗口 → 启动报
 * {@code module permit exceeds runtime window}），报错里一个字都不会提到属性名。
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
                "readyQueueCapacity=\"65536\" moduleMaxConcurrentTasks=\"256\" windowFctor=\"384\""));

        assertTrue("报错必须指出是哪个属性名不认识：" + message, message.contains("windowFctor"));
        assertTrue("报错必须给出最接近的合法名：" + message, message.contains("did you mean windowFactor"));
        assertTrue("报错必须说清后果（静默回退默认值）：" + message, message.contains("静默回退默认值"));
    }

    @Test
    public void misspelledProfileAttributeFails() {
        String message = expectFailure(document(
                "<Common windowFactor=\"384\"/>"
                        + "<Global maxConcurrentTasks=\"0\" mailboxCapacityy=\"2048\"/>"
                        + "<Sworn maxConcurrentTasks=\"0\"/>"));

        assertTrue(message, message.contains("mailboxCapacityy"));
        assertTrue(message, message.contains("did you mean mailboxCapacity"));
    }

    @Test
    public void unknownAttributeWithoutCloseMatchDoesNotGuess() {
        String message = expectFailure(baseline("windowFactor=\"384\" totallyDifferent=\"1\""));

        assertTrue(message, message.contains("totallyDifferent"));
        assertFalse("没有足够接近的名字时不要给误导性的 did you mean：" + message,
                message.contains("did you mean"));
    }

    @Test
    public void misspelledNodeFailsBeforeReportingMissingNode() {
        String message = expectFailure(document(
                "<Commom windowFactor=\"384\"/>"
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
                "<Common windowFactor=\"384\"/>"
                        + "<Global maxConcurrentTasks=\"0\"/>"
                        + "<Global maxConcurrentTasks=\"128\"/>"
                        + "<Sworn maxConcurrentTasks=\"0\"/>"));

        assertTrue("报错必须指名重复的节点：" + message, message.contains("Duplicate node <Global>"));
        assertTrue("报错必须说清「后一份不生效」：" + message, message.contains("不会生效"));
    }

    @Test
    public void rootAttributesAreRejected() {
        String message = expectFailure("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<ActorRuntimeConfig version=\"2\">"
                + "<Common windowFactor=\"384\"/>"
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
     * 乱序恰好等于字典序的概率可以忽略；若用只有 3 个键的 {@code <Common>}，有 1/6 概率蒙对）。
     */
    @Test
    public void errorMessageIsDeterministic() {
        String bad = document(
                "<Common windowFactor=\"384\"/>"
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
     * 这条用例守的是"守卫本身不要过度拦截"。
     */
    @Test
    public void multipleModuleOverridesAreStillAllowed() throws Exception {
        ActorRuntimeConfig config = ActorRuntimeConfig.parse(new ByteArrayInputStream(document(
                "<Common windowFactor=\"384\"/>"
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
     * {@code xmlns} / {@code xmlns:*} 是文档元数据，不是配置项：加 schema 声明不该卡住启动。
     */
    @Test
    public void namespaceDeclarationsAreNotTreatedAsUnknownKeys() throws Exception {
        ActorRuntimeConfig config = ActorRuntimeConfig.parse(new ByteArrayInputStream(
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<ActorRuntimeConfig xmlns=\"urn:actor-runtime\""
                        + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">"
                        + "<Common windowFactor=\"384\"/>"
                        + "<Global maxConcurrentTasks=\"0\"/>"
                        + "<Sworn maxConcurrentTasks=\"0\"/>"
                        + "</ActorRuntimeConfig>").getBytes(StandardCharsets.UTF_8)));

        assertEquals(384, config.windowFactor());
    }

    /**
     * 真实误用：{@code maxConcurrentTasks} 是 {@code <Global>} / {@code <Sworn>} 的键，
     * 而 {@code <Common>} 上叫 {@code moduleMaxConcurrentTasks}。名字很像，写到 {@code <Common>}
     * 上是很自然的手误 —— 以前它被静默忽略，配的人以为改了"模块额度"。
     */
    @Test
    public void profileKeyWrittenOnCommonFailsWithTheRightSuggestion() {
        String message = expectFailure(baseline("windowFactor=\"384\" maxConcurrentTasks=\"256\""));

        assertTrue(message, message.contains("maxConcurrentTasks"));
        assertTrue("必须指出 Common 上那个真正的名字：" + message,
                message.contains("did you mean moduleMaxConcurrentTasks"));
    }

    /**
     * 白名单冻结：属性表一旦变化，必须有人显式改这份期望值。
     * <p>
     * 判据是"新增/删除一个键要在 diff 里看得见"—— 否则很容易出现
     * "解析器读了 {@code newKey}，白名单忘了加，于是合法配置启动失败"，
     * 或者反过来"白名单加了 {@code newKey}，但没有任何代码读它，于是配了也没用"。
     * <p>
     * 注意线程池版的 {@code Common} 比本模块多两个键
     * （{@code sharedWorkerPoolSize} / {@code sharedWorkerQueueCapacity}），
     * 那份表在 {@code actor-pool} 的同类用例里，两边<b>各自冻结</b>、不共享：
     * 池大小既是工作线程数也是窗口封顶值，这个语义只存在于线程池版。
     */
    @Test
    public void allowedAttributeTableIsFrozen() {
        Map<String, Set<String>> expected = new LinkedHashMap<>();
        expected.put("ActorRuntimeConfig", Set.of());
        expected.put("Common", Set.of("readyQueueCapacity", "moduleMaxConcurrentTasks", "windowFactor"));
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
