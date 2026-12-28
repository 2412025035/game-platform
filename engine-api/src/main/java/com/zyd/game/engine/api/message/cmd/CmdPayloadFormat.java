package com.zyd.game.engine.api.message.cmd;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import io.netty.buffer.ByteBuf;

import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.engine.api.constants.ConfigConst;

/**
 * 扩展 Protobuf 消息的<b>载荷格式</b>轴：帧体里的业务数据是 Protobuf 二进制还是 JSON 文本。
 * <p>
 * 与 {@link CmdWireMode}（帧格式轴）正交，两者组合出 4 种线格式。
 * <p>
 * <b>我为什么把它单独抽出来</b>：它同时决定三件事 ——
 * cmd 字符串的长度前缀宽度、载荷的解析方式、载荷的序列化方式。
 * 这三件事过去在 4 个类里各抄了一遍（{@code *_FromPB} / {@code *_FromJson} /
 * {@code *_ToPB} / {@code *_ToJson}），其中 cmd 前缀宽度抄错一次就会让
 * <b>cmd 与载荷边界整体错位</b>（不是抛异常，而是读出一个错的 cmd，
 * 表现为「消息发出去没人回」）。现在只有这里一个定义点。
 *
 * @see CmdWireMode
 */
public enum CmdPayloadFormat {

	/**
	 * Protobuf 二进制载荷。cmd 前缀宽度我取 {@code CMD_PB_MESSAGE_CMD_STRING_PREFIX_LENGTH}。
	 */
	PROTOBUF(ConfigConst.CMD_PB_MESSAGE_CMD_STRING_PREFIX_LENGTH, ConfigConst.CMD_PB_MESSAGE_SEQ_FIELD_LENGTH) {
		@Override
		public ProtobufMessage decode(String msgClsName, byte[] bytes, int off, int len) {
			return ProtobufMessage.create(msgClsName, bytes, off, len);
		}

		@Override
		public EncodedPayload encode(ProtobufMessage message) {
			// 我不预先序列化：长度与写出都直接问 protobuf，省掉一次中间数组。
			return new MessagePayload(message);
		}
	},

	/**
	 * JSON 文本载荷。cmd 前缀宽度 {@code CMD_JSON_MESSAGE_CMD_STRING_PREFIX_LENGTH}。
	 * <p>
	 * 注意 JSON 是<b>文本</b>：帧体里是 UTF-8 字节，长度按字节数算（不是字符数）——
	 * 我用字符数算过一次，含中文的载荷立刻对不上。
	 */
	JSON(ConfigConst.CMD_JSON_MESSAGE_CMD_STRING_PREFIX_LENGTH, ConfigConst.CMD_JSON_MESSAGE_SEQ_FIELD_LENGTH) {
		@Override
		public ProtobufMessage decode(String msgClsName, byte[] bytes, int off, int len) {
			return ProtobufMessage.createFromJsonByteArray(msgClsName, bytes, off, len);
		}

		@Override
		public EncodedPayload encode(ProtobufMessage message) {
			// 我必须在这里就序列化一次并留住结果：JsonFormat 的输出不保证两次调用逐字节相同
			// （字段顺序、空白由打印器决定），先算长度再写出会得到"长度与实际字节不符"的帧。
			return new JsonPayload(message.toJsonString());
		}
	};

	private final int cmdPrefixLength;
	private final int seqFieldLength;

	CmdPayloadFormat(int cmdPrefixLength, int seqFieldLength) {
		this.cmdPrefixLength = cmdPrefixLength;
		this.seqFieldLength = seqFieldLength;
	}

	/**
	 * 由「输入是 Protobuf 还是 JSON」的布尔开关取格式。
	 * <p>
	 * 这个布尔来自配置（{@code MessageHandlerFactory} 按处理器配置传入），
	 * 所以我保留布尔入口而不是让调用方去查枚举 —— 配置的含义就是「上下行都用哪种格式」，
	 * 让调用方自己翻译成枚举只会多一处可能写反的地方。
	 *
	 * @param isProtobufInput 配置里声明的是 Protobuf 载荷
	 */
	public static CmdPayloadFormat of(boolean isProtobufInput) {
		return isProtobufInput ? PROTOBUF : JSON;
	}

	/** cmd 字符串的长度前缀宽度。我要求读写两侧取同一个值，否则 cmd 与载荷的边界会错位。 */
	public int cmdPrefixLength() {
		return cmdPrefixLength;
	}

	/**
	 * 序号字段的宽度。我说明它只在 {@link CmdWireMode#WITH_SEQ} 下才会被写到帧里。
	 * <p>
	 * 两种格式目前都是 4，但常量是分开的，所以这里也分开取 —— 我不因为「数值一样」
	 * 就把它们合并成一个，否则将来只改其中一处时行为会悄悄跟着另一处变。
	 */
	public int seqFieldLength() {
		return seqFieldLength;
	}

	/**
	 * 把帧体里的载荷字节解析成消息。我把"从哪个下标、读多长"作为参数传进来，实现不该自己去猜边界。
	 *
	 * @param msgClsName 消息全限定类名（由 cmd 映射得到）
	 * @param bytes      承载载荷的字节数组
	 * @param off        载荷起始下标
	 * @param len        载荷长度
	 */
	public abstract ProtobufMessage decode(String msgClsName, byte[] bytes, int off, int len);

	/** 把消息编码成可以写进帧体的载荷。我让它返回"已编码"对象，而不是裸字节，见 {@link EncodedPayload}。 */
	public abstract EncodedPayload encode(ProtobufMessage message);

	/**
	 * 已编码的载荷：既能报出长度（用于算总长度字段），也能写出字节。
	 * <p>
	 * <b>我为什么做成「先编码再问长度」而不是两个独立方法</b>：JSON 格式下长度必须先序列化才知道，
	 * 分成两个方法就会序列化两次，而两次结果不保证逐字节相同（见 {@link #JSON} 的说明）。
	 */
	public interface EncodedPayload {

		/** 载荷字节数（不含 cmd 字段与序号字段）。我按字节算而不是按字符算，含中文时两者不同。 */
		int length();

		/** 把载荷写进输出流。我不让它返回数组：那会为每帧多一次拷贝。 */
		void writeTo(OutputStream out) throws IOException;

		/** 把载荷直接写进 ByteBuf（P1-2：PB 路径免去匿名 OutputStream 包装）。默认实现走输出流兼容。 */
		default void writeTo(ByteBuf out) throws IOException {
			byte[] bytes = byteArray();
			out.writeBytes(bytes, 0, length());
		}

		/** 供默认 {@link #writeTo(ByteBuf)} 获取连续字节数组；直接覆写该方法的实现无需实现它。 */
		default byte[] byteArray() {
			throw new UnsupportedOperationException();
		}

		/** 供日志使用的可读形式。我明确它不参与协议：改它的格式不会破坏线格式。 */
		String describe();
	}

	private static final class MessagePayload implements EncodedPayload {

		private final ProtobufMessage message;

		MessagePayload(ProtobufMessage message) {
			this.message = message;
		}

		@Override
		public int length() {
			return message.getSerializedSize();
		}

		@Override
		public void writeTo(OutputStream out) throws IOException {
			message.writeTo(out);
		}

		@Override
		public void writeTo(ByteBuf out) throws IOException {
			out.writeBytes(serializeExact(message));
		}

		@Override
		public byte[] byteArray() {
			return serializeExact(message);
		}

		@Override
		public String describe() {
			return message.toString();
		}
	}

	/** 按 {@link ProtobufMessage#getSerializedSize()} 精确写入新数组；调用方独占缓冲，无需加锁。 */
	private static byte[] serializeExact(ProtobufMessage message) {
		int size = message.getSerializedSize();
		byte[] bytes = new byte[size];
		ExactArrayOutputStream out = new ExactArrayOutputStream(bytes);
		message.writeTo(out);
		out.verifyFullyWritten();
		return bytes;
	}

	/** 单线程定长写出目标：每次使用前新建，不做跨线程共享。 */
	private static final class ExactArrayOutputStream extends OutputStream {

		private final byte[] target;
		private int pos;

		ExactArrayOutputStream(byte[] target) {
			this.target = target;
		}

		@Override
		public void write(int b) {
			if (pos >= target.length) {
				throw new IllegalStateException("protobuf 写出超过声明长度：" + target.length);
			}
			target[pos++] = (byte) b;
		}

		@Override
		public void write(byte[] b, int off, int len) {
			if ((off | len | (off + len) | (b.length - (off + len))) < 0) {
				throw new IndexOutOfBoundsException("off=" + off + ", len=" + len + ", size=" + b.length);
			}
			if (len > target.length - pos) {
				throw new IllegalStateException("protobuf 写出超过声明长度：" + target.length);
			}
			System.arraycopy(b, off, target, pos, len);
			pos += len;
		}

		void verifyFullyWritten() {
			if (pos != target.length) {
				throw new IllegalStateException(
						"protobuf 实际写出长度与 getSerializedSize() 不一致：期望 " + target.length + "，实际 " + pos);
			}
		}
	}

	private static final class JsonPayload implements EncodedPayload {

		private final byte[] bytes;

		JsonPayload(String json) {
			this.bytes = json.getBytes(StandardCharsets.UTF_8);
		}

		@Override
		public int length() {
			return bytes.length;
		}

		@Override
		public void writeTo(OutputStream out) throws IOException {
			out.write(bytes);
		}

		@Override
		public void writeTo(ByteBuf out) {
			out.writeBytes(bytes);
		}

		@Override
		public byte[] byteArray() {
			return bytes;
		}

		@Override
		public String describe() {
			return new String(bytes, StandardCharsets.UTF_8);
		}
	}

}