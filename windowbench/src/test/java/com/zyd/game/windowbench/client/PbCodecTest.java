package com.zyd.game.windowbench.client;

import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;
import com.zyd.game.protobuf.support.ProtobufMessage;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collection;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * <b>协议契约回归</b>：<b>直接对着真实 proto 产物</b>（{@code .ds} 描述符集合 + {@code proto_mapping.xml}）跑。
 * <p>
 * 为什么不做成"用假的映射文件测"：这一层唯一的价值就是"字节和线上一致"。
 * 假映射只能证明代码能跑通，证明不了协议对得上。所以这里的断言全部是
 * "从真实 proto 推导出来的具体值"（类名、字段名、往返后的字段值）。
 * <p>
 * <b>缺产物时整类 skipped</b>（{@link ProtoFixtures}）：纯 {@code platform/} 检出下没有真实协议，
 * 本类不执行是<b>正确</b>的结论，不是漏检 —— {@code PbCodec} 的机制覆盖由
 * {@link PbCodecMechanicsTest} 用自有夹具保证（那一类永远跑）。
 * <p>
 * 唯一的例外是最后两条"路径写错必须立刻报错"的用例 —— 它们故意指向不存在的路径，
 * 验证加载失败不会被静默吞掉。
 */
public class PbCodecTest {

    private static PbCodec codec;

    @BeforeClass
    public static void loadRealProto() {
        ProtoFixtures.assumeProtoAssetsAvailable();
        codec = PbCodec.load();
    }

    /**
     * cmd 到类名必须能从 proto 映射里查出来，且<b>上行/下行分开</b>。
     * <p>
     * 如果这里查错（例如把响应类当请求类发出去），服务端的解码会直接失败或解析出空消息，
     * 表现为"服务器不回"或"字段全是默认值"，非常难查。
     * <p>
     * <b>只断言"类名与 cmd 的对应关系"，不写死包名</b>：包名属于被测业务服 proto 的数据契约，
     * 抄进本仓库没有意义；这条用例要守的是「哪个 cmd 映射到哪个类、上行与下行不许混」。
     */
    @Test
    public void shouldResolveLoginCmdFromProtoMapping() {
        String testLoginRequest = codec.requestClass(PbCodec.CMD_TEST_LOGIN);
        String testLoginResponse = codec.responseClass(PbCodec.CMD_TEST_LOGIN);
        String loginRequest = codec.requestClass(PbCodec.CMD_LOGIN);
        String loginResponse = codec.responseClass(PbCodec.CMD_LOGIN);

        assertTrue("80_1 的请求类名: " + testLoginRequest, testLoginRequest.endsWith(".TestLoginRequest"));
        assertTrue("80_1 的响应类名: " + testLoginResponse, testLoginResponse.endsWith(".TestLoginResponse"));
        assertTrue("登录请求类名: " + loginRequest, loginRequest.endsWith(".LoginRequest"));
        assertTrue("登录响应类名: " + loginResponse, loginResponse.endsWith(".LoginResponse"));
        assertFalse("上行与下行不能是同一个类", testLoginRequest.equals(testLoginResponse));
    }

    /**
     * 登录请求：填字段 → 序列化 → 反序列化，字段必须逐一对上。
     */
    @Test
    public void shouldRoundTripTestLoginRequest() {
        ProtobufMessage request = codec.newRequest(PbCodec.CMD_TEST_LOGIN);
        request.putString("account", "bench-000001");
        request.putInt("zoneId", 1001);
        request.putString("clientVersion", "1.0.0-bench");

        byte[] wire = codec.encode(request);
        assertTrue("有字段的消息序列化后不该为空", wire.length > 0);

        ProtobufMessage back = codec.decodeRequest(PbCodec.CMD_TEST_LOGIN, wire);
        assertEquals("bench-000001", back.getString("account"));
        assertEquals(1001, back.getInt("zoneId"));
        assertEquals("1.0.0-bench", back.getString("clientVersion"));
    }

    /**
     * 登录响应：按 proto 字段名解析。
     * <p>
     * 这两条锁住的是"发送/解析用的是能对上服务端的那套定义"，而不是我在代码里
     * 手写的一个 JSON 字段名清单。
     */
    @Test
    public void shouldParseTestLoginResponseFields() {
        ProtobufMessage response = ProtobufMessage.create(codec.responseClass(PbCodec.CMD_TEST_LOGIN));
        response.putInt("resultConst", PbCodec.LOGIN_RESULT_SUCCESS);
        response.putLong("rqstMsgSeed", 123456789L);
        response.putLong("userId", 987654321L);
        response.putInt("zoneId", 1001);
        response.putString("zoneName", "bench-zone");

        byte[] wire = codec.encode(response);
        ProtobufMessage back = codec.decodeResponse(PbCodec.CMD_TEST_LOGIN, wire);

        assertEquals(PbCodec.LOGIN_RESULT_SUCCESS, back.getInt("resultConst"));
        assertEquals(123456789L, back.getLong("rqstMsgSeed"));
        assertEquals(987654321L, back.getLong("userId"));
        assertEquals(1001, back.getInt("zoneId"));
        assertEquals("bench-zone", back.getString("zoneName"));
    }

    /**
     * 没有字段的消息必须序列化成 <b>0 字节</b>。
     * <p>
     * 这不是边界情况而是常态：proto3 不传默认值，服务端对"无内容的应答"（例如某些通知类下行）
     * 就发 0 字节载荷。压测端的消息层必须能处理长度为 0 的载荷，否则会在这些消息上错位。
     */
    @Test
    public void shouldEncodeEmptyMessageToZeroBytes() {
        byte[] wire = codec.encode(codec.newRequest(PbCodec.CMD_TEST_LOGIN));
        assertEquals("未设字段的消息应序列化为 0 字节", 0, wire.length);
    }

    /**
     * 0 字节载荷必须能反序列化成一条<b>字段全为默认值</b>的消息，而不是抛异常。
     */
    @Test
    public void shouldDecodeEmptyPayload() {
        ProtobufMessage empty = codec.decodeResponse(PbCodec.CMD_TEST_LOGIN, new byte[0]);
        assertNotNull(empty);
        assertEquals("未设置的 int32 应为 0", 0, empty.getInt("resultConst"));
        assertEquals("未设置的 string 应为空", "", empty.getString("resultMsg"));
    }

    /**
     * 同一个消息重复编码必须得到<b>完全一致</b>的字节。
     * <p>
     * 若序列化结果不稳定，同一份压测脚本会产生不同大小的包，"客户端上行字节数"这类指标
     * 就不可复现，跨轮次对比也就失去意义。
     */
    @Test
    public void shouldEncodeDeterministically() {
        ProtobufMessage request = codec.newRequest(PbCodec.CMD_TEST_LOGIN);
        request.putString("account", "bench-000002");
        request.putInt("zoneId", 1001);

        byte[] first = codec.encode(request);
        byte[] second = codec.encode(request);
        org.junit.Assert.assertArrayEquals("重复编码必须字节一致", first, second);
    }

    /**
     * 复用的编码缓冲必须每次都从头写。
     * <p>
     * 这是复用缓冲最容易踩的坑：忘了 reset 就会把上一条消息的尾巴带上，
     * 发出去的是"上一条的后半段 + 这一条"，服务端要么解析失败要么字段错乱。
     * 所以专门用"先编一条长的、再编一条短的"把这个坑钉住。
     */
    @Test
    public void shouldNotLeakPreviousMessageThroughReusedBuffer() {
        ProtobufMessage longMsg = codec.newRequest(PbCodec.CMD_TEST_LOGIN);
        longMsg.putString("account", "a-very-long-account-name-that-fills-the-buffer-0123456789");
        longMsg.putString("clientVersion", "1.0.0-bench-long");
        byte[] longWire = codec.encode(longMsg);

        ProtobufMessage shortMsg = codec.newRequest(PbCodec.CMD_TEST_LOGIN);
        shortMsg.putInt("zoneId", 7);
        byte[] shortWire = codec.encode(shortMsg);

        assertTrue("前置条件：长消息应比短消息长", longWire.length > shortWire.length);
        assertEquals("短消息的字节必须只由短消息决定", shortMsg.getSerializedSize(), shortWire.length);
        ProtobufMessage back = codec.decodeRequest(PbCodec.CMD_TEST_LOGIN, shortWire);
        assertEquals(7, back.getInt("zoneId"));
        assertEquals("复用的缓冲不能把上一条的字段带过来", "", back.getString("account"));
    }

    /**
     * <b>整份协议都要能驱动</b>：映射里每一个上行 cmd 都必须在描述符集合里找到对应类型。
     * <p>
     * 这条用例的价值在于它覆盖的是<b>全部</b> proto（不是只有登录那几条）。压测的目标是
     * "整体业务场景编排"，脚本会用到几十上百个 cmd；如果描述符集合与映射有任何一个不匹配，
     * 那条场景就会在跑到一半时炸掉。这里一次把整份协议验证完。
     */
    @Test
    public void shouldResolveEveryMappedRequestCmd() {
        Collection<String> cmds = ProtobufMappingPool.instance.getCmdsByMappingType(ProtobufMappingType.REQUEST);
        assertTrue("映射里的上行 cmd 数量过少，映射文件可能没读全: " + cmds.size(), cmds.size() > 100);

        for (String cmd : cmds) {
            String clsName = codec.requestClass(cmd);
            assertTrue("cmd=" + cmd + " 的类名不带包名: " + clsName, clsName.contains("."));
            // 建不出来就说明描述符池里没有这个类型
            assertNotNull("cmd=" + cmd + " 建不出消息（类名 " + clsName + "）", codec.newRequest(cmd));
        }
    }

    /**
     * 下行同理：每个响应 cmd 都要能查到响应类。
     */
    @Test
    public void shouldResolveEveryMappedResponseCmd() {
        Collection<String> cmds = ProtobufMappingPool.instance.getCmdsByMappingType(ProtobufMappingType.RESPONSE);
        assertTrue("映射里的下行 cmd 数量过少: " + cmds.size(), cmds.size() > 100);

        for (String cmd : cmds) {
            ProtobufMessage msg = codec.decodeResponse(cmd, new byte[0]);
            assertNotNull("cmd=" + cmd + " 应该能建出空的响应消息", msg);
        }
    }

    /**
     * 未定义的 cmd 必须<b>立刻</b>报一个能定位的错，而不是返回 null 让调用方空指针。
     */
    @Test
    public void shouldRejectUnknownCmd() {
        try {
            codec.requestClass("999_999");
            fail("未定义的 cmd 必须报错");
        } catch (IllegalStateException expected) {
            assertTrue("错误信息要含 cmd: " + expected.getMessage(), expected.getMessage().contains("999_999"));
        }
    }

    /**
     * cmd 大小写敏感：{@code 0_A} 是踢下线通知，{@code 0_a} 不是。
     * <p>
     * 压测脚本里手写 cmd 很容易把大小写写错（十六进制位用了小写），
     * 这条确保写错时是"明确报错"而不是"发出去没人回"。
     */
    @Test
    public void shouldBeCaseSensitiveOnCmd() {
        assertNotNull("0_A 应该能查到（踢下线通知）", codec.responseClass("0_A"));
        try {
            codec.responseClass("0_a");
            fail("小写 cmd 不应被接受");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("0_a"));
        }
    }

    /**
     * 描述符目录不存在时必须立刻失败。
     * <p>
     * {@code loadFiles} 对不存在的路径是静默返回的，如果不在这里拦住，
     * 之后每个 cmd 都会报"查不到类名"，排查方向会被带偏到协议上。
     */
    @Test
    public void shouldFailFastWhenDescriptorSetMissing() {
        Path missing = Paths.get("no-such-proto-desc-set-dir");
        try {
            PbCodec.load(missing, codec.mappingPath());
            fail("描述符目录不存在时必须失败");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("no-such-proto-desc-set-dir"));
        }
    }

    /**
     * 映射文件不存在时必须立刻失败。
     */
    @Test
    public void shouldFailFastWhenMappingMissing() {
        Path missing = Paths.get("no-such-proto-mapping.xml");
        try {
            PbCodec.load(codec.descriptorSetDir(), missing);
            fail("映射文件不存在时必须失败");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("no-such-proto-mapping"));
        }
    }
}
