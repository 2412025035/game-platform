package com.zyd.game.engine.message.cmd;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.api.message.MessageCreator;
import com.zyd.game.engine.api.message.MessageTypes;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;

/**
 * 扩展 Protobuf 消息族的<b>字节级</b>回归用例。
 * <h2>它守什么</h2>
 * {@code CmdPb*} 这套编解码是"客户端与服务器之间的字节契约"。它有两个互相正交的轴：
 * <ul>
 *   <li><b>帧格式</b>：带序号（帧内有 4 字节序号）或不带序号；</li>
 *   <li><b>载荷格式</b>：Protobuf 二进制或 JSON 文本。</li>
 * </ul>
 * 两个轴组合出 4 种线格式。这 4 种的<b>帧内字段顺序、长度前缀宽度、总长度字段的算法</b>
 * 只要有一处变化，线上就不再互通，而且症状是"对方解析出乱码或直接断开"，
 * 从日志上完全看不出是哪一层写错了。所以这里把 4 种组合的<b>完整字节</b>固定。
 *
 * <h2>为什么自己造协议而不是用仓库里真实的那份</h2>
 * 真实的 {@code .ds} / {@code proto_mapping.xml} 是外部的 {@code 业务服工程} 的构建产物，
 * 既不在 classpath 上、也不该让自有模块的用例去依赖一个"最终会被删掉的模块"的输出。
 * 这里用 {@code protobuf-java} 现场构造一份最小描述符集（两个消息、各两个字段），
 * 覆盖的是<b>同一套解析路径</b>（{@code ProtobufDescriptorPool} + {@code ProtobufMappingPool}），
 * 但用例是自包含、离线可跑、结果确定的。
 *
 * <h2>为什么断言写成硬编码字节而不是"往返相等"</h2>
 * 往返相等只能证明"自己写、自己读"一致，两处一起写错时照样通过。
 * 硬编码字节是外部契约（对端客户端按这个格式实现），改了就失败。
 * 其中 {@code 08 07} 是 protobuf 对 {@code int32 value = 1} 取 7 的标准编码
 * （field 1 / varint / 值 7），不是从被测代码里抄来的。
 */
public class CmdPbWireFormatTest {

	/** 测试样例定义只有一处（{@link CmdWireFixture}），这里保留短名以免动到下面所有断言。 */
	private static final String REQ_CLASS = CmdWireFixture.REQUEST_CLASS;
	private static final String RESP_CLASS = CmdWireFixture.RESPONSE_CLASS;
	private static final String CMD = CmdWireFixture.CMD;
	private static final int VALUE = 7;

	/** protobuf 对 {@code int32 value = 1} 取 7 的编码（tag 0x08 + varint 0x07）。 */
	private static final byte[] PAYLOAD = {0x08, 0x07};

	/** JSON 载荷（响应）：{@code JsonFormat.printer().printingEnumsAsInts().omittingInsignificantWhitespace().includingDefaultValueFields()} 的输出。 */
	private static final byte[] JSON_PAYLOAD = "{\"value\":7,\"text\":\"\"}".getBytes(StandardCharsets.UTF_8);

	/** JSON 载荷（请求）：{@code TestRequest} 只有 value 一个字段。 */
	private static final byte[] JSON_REQ_PAYLOAD = "{\"value\":7}".getBytes(StandardCharsets.UTF_8);

	@BeforeClass
	public static void installFixtureProtocol() throws IOException {
		// 测试样例只定义一次（CmdWireFixture），写完直接装池；装不上会在 loadIntoPools 里自检失败，
		// 否则后面每条断言都会因为"查不到类名"而失败，看起来像协议问题、实际是测试样例没装上。
		CmdWireFixture.loadIntoPools(CmdWireFixture.writeDefault());
	}

	// ================= 上行：4 种组合的解析 =================

	@Test
	public void withSeqProtobufRequestParsesSeqCmdAndPayload() {
		MessageCreator<AbstractCmdPbWithSeqRequest, CmdPbResponse> creator = new CmdPbWithSeqMessageCreator(true);

		AbstractCmdPbWithSeqRequest request = creator.createReq(withSeqFrame(123, CMD, PAYLOAD));

		assertEquals(MessageTypes.EXTENSION_PROTOBUF_WITH_SEQ, request.getMessageType());
		assertEquals("cmd 必须从帧里读出来（1 字节长度前缀）", CMD, request.getCmd());
		assertEquals("序号必须读在第 1 个字段（4 字节 int）", 123, request.getSeq());
		assertEquals(VALUE, request.toProtobufMessage(REQ_CLASS).getInt("value"));
	}

	@Test
	public void withoutSeqProtobufRequestParsesCmdAndPayload() {
		MessageCreator<AbstractCmdPbWithoutSeqRequest, CmdPbResponse> creator = new CmdPbWithoutSeqMessageCreator(true);

		AbstractCmdPbWithoutSeqRequest request = creator.createReq(withoutSeqFrame(CMD, PAYLOAD));

		assertEquals(MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, request.getMessageType());
		assertEquals(CMD, request.getCmd());
		assertEquals("不带序号的帧里不能读掉 4 个字节，否则 cmd 会错位", VALUE,
				request.toProtobufMessage(REQ_CLASS).getInt("value"));
	}

	@Test
	public void withSeqJsonRequestParsesSeqCmdAndPayload() {
		MessageCreator<AbstractCmdPbWithSeqRequest, CmdPbResponse> creator = new CmdPbWithSeqMessageCreator(false);

		AbstractCmdPbWithSeqRequest request = creator.createReq(withSeqFrame(1, CMD, JSON_REQ_PAYLOAD));

		assertEquals(MessageTypes.EXTENSION_PROTOBUF_WITH_SEQ, request.getMessageType());
		assertEquals(CMD, request.getCmd());
		assertEquals(1, request.getSeq());
		assertEquals("JSON 载荷必须按 UTF-8 文本解析，不能走二进制路径", VALUE,
				request.toProtobufMessage(REQ_CLASS).getInt("value"));
	}

	@Test
	public void withoutSeqJsonRequestParsesCmdAndPayload() {
		MessageCreator<AbstractCmdPbWithoutSeqRequest, CmdPbResponse> creator = new CmdPbWithoutSeqMessageCreator(false);

		AbstractCmdPbWithoutSeqRequest request = creator.createReq(withoutSeqFrame(CMD, JSON_REQ_PAYLOAD));

		assertEquals(MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ, request.getMessageType());
		assertEquals(CMD, request.getCmd());
		assertEquals(VALUE, request.toProtobufMessage(REQ_CLASS).getInt("value"));
	}

	// ================= 下行：4 种组合的完整字节 =================

	/**
	 * 带序号 + Protobuf：{@code [4字节总长][1字节类型][4字节序号][1字节cmd长][cmd][protobuf]}。
	 * <p>
	 * 总长 = 载荷(2) + 序号(4) + cmd字段(4) + 类型字段(1) = 11 = 0x0B。
	 */
	@Test
	public void withSeqProtobufResponseHasExactWireBytes() {
		assertArrayEquals(
				"带序号 Protobuf 响应的帧布局变了：对端会解析出错位",
				hex("00 00 00 0B 04 00 00 00 00 03 54 5F 31 08 07"),
				wireBytes(withSeqResponse(true)));
	}

	/**
	 * 不带序号 + Protobuf：{@code [4字节总长][1字节类型][1字节cmd长][cmd][protobuf]}。
	 * <p>
	 * 总长 = 载荷(2) + cmd字段(4) + 类型字段(1) = 7 = 0x07。
	 */
	@Test
	public void withoutSeqProtobufResponseHasExactWireBytes() {
		assertArrayEquals(
				"不带序号 Protobuf 响应的帧布局变了（多写/少写 4 个序号字节都会在这里失败）",
				hex("00 00 00 07 02 03 54 5F 31 08 07"),
				wireBytes(withoutSeqResponse(true)));
	}

	/**
	 * 带序号 + JSON：载荷是 UTF-8 的 JSON 文本（21 字节）。
	 * <p>
	 * 总长 = 载荷(21) + 序号(4) + cmd字段(4) + 类型字段(1) = 30 = 0x1E。
	 */
	@Test
	public void withSeqJsonResponseHasExactWireBytes() {
		assertArrayEquals(
				"带序号 JSON 响应的帧布局变了",
				concat(hex("00 00 00 1E 04 00 00 00 00 03 54 5F 31"), JSON_PAYLOAD),
				wireBytes(withSeqResponse(false)));
	}

	/**
	 * 不带序号 + JSON。
	 * <p>
	 * 总长 = 载荷(21) + cmd字段(4) + 类型字段(1) = 26 = 0x1A。
	 */
	@Test
	public void withoutSeqJsonResponseHasExactWireBytes() {
		assertArrayEquals(
				"不带序号 JSON 响应的帧布局变了",
				concat(hex("00 00 00 1A 02 03 54 5F 31"), JSON_PAYLOAD),
				wireBytes(withoutSeqResponse(false)));
	}

	// ================= 测试样例 =================

	private static CmdPbResponse withSeqResponse(boolean protobuf) {
		CmdPbResponse response = new CmdPbWithSeqMessageCreator(protobuf).createResp();
		response.setContent(CMD, responseMessage());
		return response;
	}

	private static CmdPbResponse withoutSeqResponse(boolean protobuf) {
		CmdPbResponse response = new CmdPbWithoutSeqMessageCreator(protobuf).createResp();
		response.setContent(CMD, responseMessage());
		return response;
	}

	private static Message responseMessage() {
		ProtobufMessage message = ProtobufMessage.create(RESP_CLASS);
		message.putInt("value", VALUE);
		return message;
	}

	/** 取一条响应的完整线字节（含 4 字节总长头）。 */
	private static byte[] wireBytes(CmdPbResponse response) {
		ByteBuf data = response.getData(1);
		try {
			return ByteBufUtil.getBytes(data);
		} finally {
			// getData 分配的是池化直接内存，不释放会拖到 GC 才还，压测里表现为"内存只涨不落"
			data.release();
		}
	}

	private static MyByteBuffer withSeqFrame(int seq, String cmd, byte[] payload) {
		ByteBuf buf = Unpooled.buffer();
		buf.writeInt(seq);
		MyByteBuffer.putPrefixedString(buf, cmd, ConfigConst.CMD_PB_MESSAGE_CMD_STRING_PREFIX_LENGTH);
		buf.writeBytes(payload);
		return new MyByteBuffer(buf);
	}

	private static MyByteBuffer withoutSeqFrame(String cmd, byte[] payload) {
		ByteBuf buf = Unpooled.buffer();
		MyByteBuffer.putPrefixedString(buf, cmd, ConfigConst.CMD_PB_MESSAGE_CMD_STRING_PREFIX_LENGTH);
		buf.writeBytes(payload);
		return new MyByteBuffer(buf);
	}

	private static byte[] hex(String spaced) {
		String[] parts = spaced.trim().split("\\s+");
		byte[] out = new byte[parts.length];
		for (int i = 0; i < parts.length; i++) {
			out[i] = (byte) Integer.parseInt(parts[i], 16);
		}
		return out;
	}

	private static byte[] concat(byte[] head, byte[] tail) {
		ByteArrayOutputStream out = new ByteArrayOutputStream(head.length + tail.length);
		out.write(head, 0, head.length);
		out.write(tail, 0, tail.length);
		return out.toByteArray();
	}
}
