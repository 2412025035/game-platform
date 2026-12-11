package com.zyd.game.windowbench.client;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.file.Path;

import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.zyd.game.protobuf.support.ProtobufMessage;

/**
 * <b>{@link PbCodec} 的机制回归</b>：用<a href="#fixture">自有的代码生成夹具</a>跑，
 * <b>不依赖外部业务服工程产出的真实协议</b>，所以在纯 {@code game-platform/} 检出下也照常执行。
 *
 * <p><b>它守的是什么</b>：编码/解码的往返、0 字节载荷、重复编码的字节稳定性、
 * 复用缓冲的重置、未定义 cmd 与大小写错误必须立刻报错、路径写错必须快速失败。
 * 这些都与「线上协议长什么样」无关 —— 协议契约由 {@link PbCodecTest} 在<b>有真实产物时</b>覆盖。
 *
 * <p><b>为什么两者必须分开</b>：过去 {@code PbCodec} 的全部覆盖都挂在真实产物上，
 * 纯 {@code game-platform/} 检出时整类被 {@code Assume} 跳过，等于核心编码逻辑零覆盖；
 * 而把真实产物塞进仓库会让「字节与线上一致」失去意义（那是被测方改协议时应该跟着变的东西）。
 *
 * <p><b>进程级单例的加载顺序</b>：描述符池是「整表替换」、映射池是「累积」。
 * 本类在 {@code @BeforeClass} 里用自己的夹具加载一次；所有依赖真实协议的用例类
 * 也各自在 {@code @BeforeClass} 里重新加载真实集合，因此两类的执行先后不影响结果。
 * 夹具的包名与 cmd 前缀（{@code bench.codec.fixture} / {@code 9_0}）刻意与真实协议不重叠。
 */
public class PbCodecMechanicsTest {

    /**
     * 夹具目录在<b>整个类期间</b>都要存在：{@link PbCodec#load} 与"路径写错必须失败"的用例
     * 都会去检查目录本身。用 {@link TemporaryFolder} 的类级规则，跑完自动清理。
     */
    @ClassRule
    public static TemporaryFolder fixtureDir = new TemporaryFolder();

    private static PbCodec codec;

    @BeforeClass
    public static void loadFixture() throws IOException {
        Path dir = fixtureDir.newFolder("codec-fixture").toPath();
        CodecMechanicsProtocol.writeFixture(dir);
        codec = PbCodec.load(dir, dir.resolve(CodecMechanicsProtocol.MAPPING_FILE),
                CodecMechanicsProtocol.CMD_ROUND_TRIP);
    }

    @Test
    public void resolvesRequestAndResponseClassesSeparately() {
        String request = codec.requestClass(CodecMechanicsProtocol.CMD_ROUND_TRIP);
        String response = codec.responseClass(CodecMechanicsProtocol.CMD_ROUND_TRIP);

        assertEquals(CodecMechanicsProtocol.PACKAGE + "." + CodecMechanicsProtocol.REQUEST_MESSAGE, request);
        assertEquals(CodecMechanicsProtocol.PACKAGE + "." + CodecMechanicsProtocol.RESPONSE_MESSAGE, response);
    }

    @Test
    public void roundTripsFieldsThroughTheWire() {
        ProtobufMessage request = codec.newRequest(CodecMechanicsProtocol.CMD_ROUND_TRIP);
        request.putString(CodecMechanicsProtocol.FIELD_TEXT, "bench-mechanics");
        request.putInt(CodecMechanicsProtocol.FIELD_ZONE_ID, 1001);

        byte[] wire = codec.encode(request);
        assertTrue("有字段的消息序列化后不该为空", wire.length > 0);

        ProtobufMessage back = codec.decodeRequest(CodecMechanicsProtocol.CMD_ROUND_TRIP, wire);
        assertEquals("bench-mechanics", back.getString(CodecMechanicsProtocol.FIELD_TEXT));
        assertEquals(1001, back.getInt(CodecMechanicsProtocol.FIELD_ZONE_ID));
    }

    @Test
    public void decodesResponseFields() {
        ProtobufMessage response = codec.decodeResponse(CodecMechanicsProtocol.CMD_ROUND_TRIP, new byte[0]);
        assertNotNull(response);
        assertEquals("未设置的 int32 应为 0", 0, response.getInt(CodecMechanicsProtocol.FIELD_RESULT));
        assertEquals("未设置的 int64 应为 0", 0L, response.getLong(CodecMechanicsProtocol.FIELD_USER_ID));
        assertEquals("未设置的 string 应为空", "", response.getString(CodecMechanicsProtocol.FIELD_MESSAGE));
    }

    @Test
    public void encodesEmptyMessageToZeroBytes() {
        byte[] wire = codec.encode(codec.newRequest(CodecMechanicsProtocol.CMD_ROUND_TRIP));
        assertEquals("未设字段的消息应序列化为 0 字节", 0, wire.length);
    }

    @Test
    public void encodesDeterministically() {
        ProtobufMessage request = codec.newRequest(CodecMechanicsProtocol.CMD_ROUND_TRIP);
        request.putString(CodecMechanicsProtocol.FIELD_TEXT, "same-input");
        request.putInt(CodecMechanicsProtocol.FIELD_ZONE_ID, 7);

        assertArrayEquals("重复编码必须字节一致",
                codec.encode(request), codec.encode(request));
    }

    @Test
    public void reusedBufferDoesNotLeakPreviousMessage() {
        ProtobufMessage longMsg = codec.newRequest(CodecMechanicsProtocol.CMD_ROUND_TRIP);
        longMsg.putString(CodecMechanicsProtocol.FIELD_TEXT, "a-rather-long-text-that-fills-the-reused-buffer");
        byte[] longWire = codec.encode(longMsg);

        ProtobufMessage shortMsg = codec.newRequest(CodecMechanicsProtocol.CMD_ROUND_TRIP);
        shortMsg.putInt(CodecMechanicsProtocol.FIELD_ZONE_ID, 7);
        byte[] shortWire = codec.encode(shortMsg);

        assertTrue("前置条件：长消息应比短消息长", longWire.length > shortWire.length);
        assertEquals("短消息的字节必须只由短消息决定", shortMsg.getSerializedSize(), shortWire.length);
        ProtobufMessage back = codec.decodeRequest(CodecMechanicsProtocol.CMD_ROUND_TRIP, shortWire);
        assertEquals(7, back.getInt(CodecMechanicsProtocol.FIELD_ZONE_ID));
        assertEquals("复用的缓冲不能把上一条的字段带过来", "",
                back.getString(CodecMechanicsProtocol.FIELD_TEXT));
    }

    @Test
    public void unknownCmdFailsImmediately() {
        try {
            codec.requestClass("9_ZZZ");
            fail("未定义的 cmd 必须立刻报错，而不是返回 null 让调用方空指针");
        } catch (IllegalStateException expected) {
            assertTrue("错误信息要含 cmd: " + expected.getMessage(), expected.getMessage().contains("9_ZZZ"));
        }
    }

    @Test
    public void cmdIsCaseSensitive() {
        assertNotNull("夹具里登记的是大写 9_A", codec.requestClass(CodecMechanicsProtocol.CMD_UPPER_ONLY));
        try {
            codec.requestClass("9_a");
            fail("小写 cmd 不应被接受");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("9_a"));
        }
    }

    @Test
    public void failsFastWhenDescriptorSetMissing() {
        try {
            PbCodec.load(Path.of("no-such-mechanics-desc-set"),
                    codec.mappingPath(), CodecMechanicsProtocol.CMD_ROUND_TRIP);
            fail("描述符目录不存在时必须失败");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("no-such-mechanics-desc-set"));
        }
    }

    @Test
    public void failsFastWhenMappingMissing() {
        try {
            PbCodec.load(codec.descriptorSetDir(), Path.of("no-such-mechanics-mapping.xml"),
                    CodecMechanicsProtocol.CMD_ROUND_TRIP);
            fail("映射文件不存在时必须失败");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("no-such-mechanics-mapping"));
        }
    }
}
