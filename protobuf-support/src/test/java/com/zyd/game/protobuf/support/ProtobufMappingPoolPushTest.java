package com.zyd.game.protobuf.support;

import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@code kind="push"} 元信息的验收：推送<b>仍然进 RESPONSE 表</b>（线上帧与回包相同），
 * 只是在同一份快照里多记一个标记。
 *
 * <h2>为什么单独一个用例类</h2>
 * {@link ProtobufMappingPool} 是进程级单例、且加载是<b>累积</b>语义：把推送样例混进
 * {@link ProtobufMappingPoolTest} 会让那边「上行表里不该出现某个 cmd」这类断言随用例顺序变化。
 * 这里用独立目录、独立 cmd 名（{@code C_PUSH} / {@code C_OVERRIDE}），与其它用例类互不影响。
 *
 * <p>
 * 找不到夹具目录时<b>明确失败</b>（不静默跳过）：跳过等于「推送标记的解析整条没被测到」。
 */
public class ProtobufMappingPoolPushTest {

    @ClassRule
    public static final TemporaryFolder TMP = new TemporaryFolder();

    private static final String PACKAGE = "test.proto";
    private static final String PUSH_CMD = "C_PUSH";
    private static final String PAIR_CMD = "C_PAIR";
    private static final String OVERRIDE_CMD = "C_OVERRIDE";

    /**
     * 消息名必须落在 {@link ProtoFixture} 已经建好的描述符里（{@code test.proto.Outer}）：
     * 映射池是进程级单例、累积语义，本类加的条目会一直留到同 JVM 的其它用例里 ——
     * 指向一个不存在的类型会让 {@link ProtoResourceConsistencyTest} 的「一致时报 0」变红。
     */
    private static final String PUSH_MESSAGE = "Outer";

    private static Path fixtureDir;

    @BeforeClass
    public static void loadFixture() throws Exception {
        fixtureDir = TMP.newFolder("push-mapping").toPath();
        writeMapping(fixtureDir.resolve("push_mapping.xml"),
                mappingXml(PUSH_CMD, true) + mappingXml(PAIR_CMD, false) + mappingXml(OVERRIDE_CMD, true));
        ProtobufMappingPool.instance.loadFiles(fixtureDir.resolve("push_mapping.xml").toString());

        if (ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE, PUSH_CMD) == null) {
            throw new IllegalStateException("推送样例没加载上（cmd=" + PUSH_CMD + "）；"
                    + "后续断言会全部失败，先把夹具路径查清楚");
        }
    }

    /** 推送不是「第三张表」：它必须仍然能从 RESPONSE 表查到类名。 */
    @Test
    public void pushCmdStaysInResponseTable() {
        assertEquals(PACKAGE + '.' + PUSH_MESSAGE,
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE, PUSH_CMD));
        assertTrue("kind=push 的 cmd 必须被 isPush 认出来",
                ProtobufMappingPool.instance.isPush(PUSH_CMD));
        assertTrue(ProtobufMappingPool.instance.getPushCmds().contains(PUSH_CMD));
    }

    /** 普通回包不能因为「进的是同一张表」被误判成推送。 */
    @Test
    public void plainResponseIsNotPush() {
        assertEquals(PACKAGE + '.' + PUSH_MESSAGE,
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE, PAIR_CMD));
        assertFalse(ProtobufMappingPool.instance.isPush(PAIR_CMD));
        assertFalse(ProtobufMappingPool.instance.getPushCmds().contains(PAIR_CMD));
    }

    /** 上行表里没有推送语义：同一个 cmd 名在上行方向查不到（样例只写 resp）。 */
    @Test
    public void pushCmdHasNoRequestEntry() {
        assertNull(ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.REQUEST, PUSH_CMD));
    }

    /** 判定大小写敏感，与 getMsgClsName 同一口径。 */
    @Test
    public void pushFlagIsCaseSensitive() {
        assertFalse(ProtobufMappingPool.instance.isPush(PUSH_CMD.toLowerCase()));
        assertFalse(ProtobufMappingPool.instance.isPush(null));
    }

    /** 只读视图：调用方不能借它改池里的标记。 */
    @Test
    public void pushViewShouldBeUnmodifiable() {
        try {
            ProtobufMappingPool.instance.getPushCmds().clear();
            org.junit.Assert.fail("返回的集合必须是只读的");
        } catch (UnsupportedOperationException expected) {
            // 期望路径
        }
    }

    /**
     * 覆盖语义与映射表一致：同一 cmd 后来被普通 {@code <resp>} 覆盖后，推送标记必须一起清掉。
     * <p>
     * 这条挡的是「两份状态各走各的」——映射已指向回包、{@code isPush} 还说是推送。
     * 只在本用例内改 {@link #OVERRIDE_CMD}，不影响其它用例断言的 cmd。
     */
    @Test
    public void laterPlainResponseClearsPushFlag() throws IOException {
        assertTrue("前置条件：覆盖前必须是推送", ProtobufMappingPool.instance.isPush(OVERRIDE_CMD));

        Path overrideDir = TMP.newFolder("push-override").toPath();
        writeMapping(overrideDir.resolve("override_mapping.xml"), mappingXml(OVERRIDE_CMD, false));
        ProtobufMappingPool.instance.loadFiles(overrideDir.resolve("override_mapping.xml").toString());

        assertFalse("被普通 resp 覆盖后不能再算推送", ProtobufMappingPool.instance.isPush(OVERRIDE_CMD));
        assertEquals(PACKAGE + '.' + PUSH_MESSAGE,
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE, OVERRIDE_CMD));
    }

    private static String mappingXml(String cmd, boolean push) {
        return "  <File file=\"push.proto\" package=\"" + PACKAGE + "\">\n"
                + "    <resp cmd=\"" + cmd + "\" message=\"" + PUSH_MESSAGE + "\""
                + (push ? " kind=\"push\"" : "") + " desc=\"push test\"/>\n"
                + "  </File>\n";
    }

    private static void writeMapping(Path file, String files) throws IOException {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<Mapping>\n" + files + "</Mapping>\n";
        Files.write(file, xml.getBytes(StandardCharsets.UTF_8));
    }
}
