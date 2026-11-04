package com.zyd.game.protobuf.support;

import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link ProtobufMappingPool} 的验收：上下行两张表分开、cmd 大小写敏感、
 * 以及<b>重复加载是累加</b>（与描述符池相反）。
 */
public class ProtobufMappingPoolTest {

    @ClassRule
    public static final TemporaryFolder TMP = new TemporaryFolder();

    private static Path fixtureDir;

    @BeforeClass
    public static void loadFixture() throws Exception {
        fixtureDir = ProtoFixture.write(TMP.newFolder("proto").toPath());
        ProtoFixture.loadIntoPools(fixtureDir);
    }

    @Test
    public void shouldResolveRequestAndResponseSeparately() {
        assertEquals(ProtoFixture.OUTER_CLASS,
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.REQUEST, ProtoFixture.CMD));
        assertEquals(ProtoFixture.OUTER_CLASS,
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE, ProtoFixture.CMD));
    }

    /**
     * cmd 是<b>大小写敏感</b>的：{@code C_1} 与 {@code c_1} 是两个不同的键。
     * 这条用例存在的意义是防止有人给 {@code getMsgClsName} 加"忽略大小写"的便利 ——
     * 线上 cmd 由协议生成，忽略大小写只会掩盖"映射文件与代码不一致"。
     */
    @Test
    public void cmdShouldBeCaseSensitive() {
        assertNull(ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.REQUEST, "c_1"));
    }

    @Test
    public void unknownCmdShouldReturnNull() {
        assertNull(ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.REQUEST, "NOT_EXIST"));
    }

    @Test
    public void shouldExposeAllCmdsOfAType() {
        assertTrue(ProtobufMappingPool.instance.getCmdsByMappingType(ProtobufMappingType.REQUEST)
                .contains(ProtoFixture.CMD));
        assertFalse("上行表里不该出现一个不存在的 cmd",
                ProtobufMappingPool.instance.getCmdsByMappingType(ProtobufMappingType.REQUEST)
                        .contains("NOT_EXIST"));
    }

    /** 返回的是只读视图：调用方不能借它改池里的表。 */
    @Test
    public void cmdViewShouldBeUnmodifiable() {
        try {
            ProtobufMappingPool.instance.getCmdsByMappingType(ProtobufMappingType.REQUEST).clear();
            org.junit.Assert.fail("返回的集合必须是只读的");
        } catch (UnsupportedOperationException expected) {
            // 期望路径
        }
    }

    /**
     * 累加语义：再加载一份<b>不同</b>的映射文件后，旧 cmd 仍然在。
     * <p>
     * 这与 {@link ProtobufDescriptorPool} 的替换语义相反，是本模块最容易踩的坑
     * （症状：cmd 查得到类名、建消息却报 type not exist）。
     */
    @Test
    public void reloadShouldAccumulateInsteadOfReplacing() throws Exception {
        Path extraDir = TMP.newFolder("extra").toPath();
        String extraCmd = "C_EXTRA";
        Files.write(extraDir.resolve("extra_mapping.xml"),
                ProtoFixture.mappingXml(extraCmd, "Outer", "Outer").getBytes(StandardCharsets.UTF_8));

        ProtobufMappingPool.instance.loadFiles(extraDir.resolve("extra_mapping.xml").toString());

        assertEquals("新 cmd 必须被加进来", ProtoFixture.OUTER_CLASS,
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.REQUEST, extraCmd));
        assertEquals("旧 cmd 必须保留（累加语义）", ProtoFixture.OUTER_CLASS,
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.REQUEST, ProtoFixture.CMD));
    }
}
