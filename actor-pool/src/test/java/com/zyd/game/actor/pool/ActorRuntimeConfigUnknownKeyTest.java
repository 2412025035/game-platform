package com.zyd.game.actor.pool;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 守住「写错的节点名 / 属性名 / 重复的单例节点必须启动期失败」这条约定。
 * <p>
 * <b>为什么这一类必须失败，而不能像未知枚举名那样回退 + WARN</b>：DOM 的
 * {@code getAttribute("windowFactor")} 对不存在的键返回<b>空串</b>，解析器把空串读成「没配」
 * 并回退默认值。于是 {@code windowFctor="384"} 的结果是「文件里写着 384、引擎用着默认值」，
 * 而<b>日志里没有任何一行</b>能区分「故意不配」与「名字拼错」。
 */
public class ActorRuntimeConfigUnknownKeyTest {

    private static String document(String children) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><ActorRuntimeConfig>"
                + children
                + "</ActorRuntimeConfig>";
    }

    private static String lanes() {
        return "<Lane name=\"CRITICAL\" window=\"64\"/>"
                + "<Lane name=\"NORMAL\" windowFactor=\"32\"/>"
                + "<Lane name=\"BEST_EFFORT\" window=\"32\"/>";
    }

    private static String baseline(String commonAttrs) {
        return document("<Common " + commonAttrs + "/>" + lanes());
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
    public void misspelledCommonAttributeFailsAndSuggestsTheRealName() {
        String message = expectFailure(baseline("readyQueueCapacity=\"65536\" readyQueueCapacty=\"1\""));

        assertTrue("报错必须指出是哪个属性名不认识：" + message, message.contains("readyQueueCapacty"));
        assertTrue("报错必须给出最接近的合法名：" + message, message.contains("did you mean readyQueueCapacity"));
        assertTrue("报错必须说清后果（静默回退默认值）：" + message, message.contains("静默回退默认值"));
    }

    @Test
    public void misspelledLaneAttributeFails() {
        String message = expectFailure(document(
                "<Lane name=\"CRITICAL\" window=\"64\" mailboxCapacityy=\"2048\"/>"
                        + "<Lane name=\"NORMAL\" windowFactor=\"32\"/>"
                        + "<Lane name=\"BEST_EFFORT\" window=\"32\"/>"));

        assertTrue(message, message.contains("mailboxCapacityy"));
        assertTrue(message, message.contains("did you mean mailboxCapacity"));
    }

    /**
     * {@code lane} 属性刻意不在任何白名单里：lane 只能由代码声明，配置不能改语义。
     */
    @Test
    public void laneAttributeOnTypeIsRejected() {
        String message = expectFailure(document(lanes()
                + "<Type name=\"hot\" cap=\"3\" lane=\"BEST_EFFORT\"/>"));
        assertTrue("配置里不允许出现 lane 属性：" + message, message.contains("lane"));
    }

    @Test
    public void unknownAttributeWithoutCloseMatchDoesNotGuess() {
        String message = expectFailure(baseline("readyQueueCapacity=\"1\" totallyDifferent=\"1\""));

        assertTrue(message, message.contains("totallyDifferent"));
        assertFalse("没有足够接近的名字时不要给误导性的 did you mean：" + message,
                message.contains("did you mean"));
    }

    @Test
    public void misspelledNodeFailsBeforeReportingMissingNode() {
        String message = expectFailure(document(
                "<Commom readyQueueCapacity=\"1\"/>" + lanes()));

        assertTrue("报错必须指出是哪个节点名不认识：" + message, message.contains("Commom"));
        assertTrue("报错必须给出最接近的合法名：" + message, message.contains("did you mean Common"));
        assertFalse("不能退化成「缺节点」：" + message, message.contains("Missing <Lane>"));
    }

    @Test
    public void duplicateSingletonNodeFailsInsteadOfSilentlyUsingTheFirst() {
        String message = expectFailure(document(
                "<Common readyQueueCapacity=\"1\"/><Common readyQueueCapacity=\"2\"/>" + lanes()));

        assertTrue("报错必须指名重复的节点：" + message, message.contains("Duplicate node <Common>"));
        assertTrue("报错必须说清「后一份不生效」：" + message, message.contains("不会生效"));
    }

    @Test
    public void rootAttributesAreRejected() {
        String message = expectFailure("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<ActorRuntimeConfig version=\"2\">" + lanes() + "</ActorRuntimeConfig>");

        assertTrue(message, message.contains("version"));
        assertTrue(message, message.contains("ActorRuntimeConfig"));
    }

    /**
     * 报错文本必须逐字确定：白名单用的是 {@code Set.of(...)}，迭代顺序每个 JVM 启动都不同。
     * <p>
     * 挑 {@code <Lane>}（6 个键）做断言：乱序恰好等于字典序的概率可以忽略。
     */
    @Test
    public void errorMessageIsDeterministic() {
        String bad = document(
                "<Lane name=\"CRITICAL\" window=\"64\" mailboxCapacityy=\"2048\"/>"
                        + "<Lane name=\"NORMAL\" windowFactor=\"32\"/>"
                        + "<Lane name=\"BEST_EFFORT\" window=\"32\"/>");

        String first = expectFailure(bad);
        String second = expectFailure(bad);

        assertEquals("同一份错误配置两次解析必须给出逐字相同的报错", first, second);
        String expectedKnown = "known="
                + new TreeSet<>(ActorRuntimeConfigParser.ALLOWED_ATTRIBUTES.get("Lane"));
        assertTrue("known 列表必须按字典序排列，实际报错：" + first, first.contains(expectedKnown));
    }

    /**
     * 多个 {@code <Lane>} / {@code <Type>} 是正常写法，不能被「重复节点」那条规则误伤。
     */
    @Test
    public void multipleLanesAndTypesAreStillAllowed() throws Exception {
        ActorRuntimeConfig config = ActorRuntimeConfig.parse(new ByteArrayInputStream(document(lanes()
                + "<Type name=\"t_one\" cap=\"7\"/>"
                + "<Type name=\"t_two\" cap=\"9\"/>")
                .getBytes(StandardCharsets.UTF_8)));

        Map<String, Integer> expected = new LinkedHashMap<>();
        expected.put("t_one", 7);
        expected.put("t_two", 9);
        assertEquals(expected, config.typePermitOverrides());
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
                        + "<Common readyQueueCapacity=\"384\"/>"
                        + lanes()
                        + "</ActorRuntimeConfig>").getBytes(StandardCharsets.UTF_8)));

        assertEquals(384, config.readyQueueCapacity());
    }

    @Test
    public void removedWindowFloorAndRecycleKeysStillFailFast() {
        for (String key : new String[]{
                "minWindowFactor",
                "mailboxRecyclerCheckMs",
                "recycleTrigger",
                "recycleCountTriggerThreshold",
                "recyclePressurePermitUsagePercent"}) {
            String xml = baseline("").replace(
                    "windowFactor=\"32\"",
                    "windowFactor=\"32\" " + key + "=\"1\"");
            String message = expectFailure(xml);
            assertTrue("已删除的旧键必须按未知属性失败: " + key + " -> " + message,
                    message.contains("Unknown attribute " + key));
        }
    }

    /**
     * 白名单冻结：属性表一旦变化，必须有人显式改这份期望值。
     */
    @Test
    public void allowedAttributeTableIsFrozen() {
        Map<String, Set<String>> expected = new LinkedHashMap<>();
        expected.put("ActorRuntimeConfig", Set.of());
        expected.put("Common", Set.of(
                "readyQueueCapacity",
                "sharedWorkerPoolSize",
                "sharedWorkerQueueCapacity"));
        expected.put("Lane", Set.of(
                "name",
                "window",
                "windowFactor",
                "maxMessagesPerSchedule",
                "mailboxCapacity",
                "lifecycle"));
        expected.put("Type", Set.of("name", "cap"));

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
