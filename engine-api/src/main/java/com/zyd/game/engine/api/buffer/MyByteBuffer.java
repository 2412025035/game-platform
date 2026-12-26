package com.zyd.game.engine.api.buffer;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.BufferUnderflowException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 自定义字节缓冲区，封装 Netty {@link ByteBuf} 提供便捷的消息读写操作。
 * <p>
 * 我加这层封装是为了两件事：
 * <ul>
 *   <li>支持直接内存(DirectBuffer)和堆内存两种模式</li>
 *   <li>提供字符串读写、varint编解码等游戏协议常用操作</li>
 *   <li>字符串按「长度前缀 + UTF-8 字节」编码，前缀宽度由 {@code prefixLength} 指定
 *       （1 字节无符号 byte / 2 字节无符号 short / 4 字节 int，见下方 PREFIX_LENGTH_* 常量）</li>
 *   <li>用于解决TCP粘包/断包时的数据缓冲和切包</li>
 * </ul>
 * <p>
 * 使用位置：{@code transport.AbstractInboundHandler}（在 engine 运行时模块）把它
 * 当作每个 Session 的输入缓冲区，累积接收的数据并切分出完整的消息包。
 */
public class MyByteBuffer {
    private static final Charset CHAR_SET = StandardCharsets.UTF_8;

    /**
     * 字符串长度前缀占 1 字节（无符号 byte，取值 0..255），故字符串的 UTF-8 字节数上限为 255。
     * <p>
     * 我保留三种前缀宽度，是因为协议历史上混用：同一个报文里不同字段宽度不同，
     * 例如 {@code engine-demo} 的管理通道命令（{@code TcpBinaryAdmin}）用 1 字节装 user/password、
     * 用 2 字节装 cmd、用 4 字节装每个 cmdArgs 元素；
     * 而扩展 PB/JSON 消息的 cmd 前缀宽度固定在
     * {@code ConfigConst.CMD_PB_MESSAGE_CMD_STRING_PREFIX_LENGTH = 1}。
     * <p>
     * 读写两侧必须用同一个宽度，否则字段边界会错位（不是抛异常，而是读出错误内容）——
     * 这类错位的现象是「业务字段莫名变成乱码」，与「宽度写错」之间没有任何字面联系，
     * 所以我把它写在常量注释上，而不是留在脑子里。
     */
    private static final int PREFIX_LENGTH_ONE_BYTE = 1;

    /**
     * 字符串长度前缀我占 2 字节（无符号 short，取值 0..65535）：1 字节对中文串太紧，4 字节每串多付 2 字节。
     */
    private static final int PREFIX_LENGTH_TWO_BYTES = 2;

    /**
     * 字符串长度前缀占 4 字节（int）。
     * <p>
     * 写侧不校验上限（理论上限 {@link Integer#MAX_VALUE}，我把原先注释掉的检查直接删了 ——
     * 注释掉的代码不可执行、也不表达任何约束）；
     * 读侧还额外受可读字节数限制，长度字段为负值直接抛 {@link RuntimeException}。
     */
    private static final int PREFIX_LENGTH_FOUR_BYTES = 4;

    /** 1 字节前缀能表示的最大长度。我把它写成常量，是为了让"超了就抛"的判据与写入处共用同一个数。 */
    private static final int MAX_ONE_BYTE_PREFIX_VALUE = 0xFF;

    /** 2 字节前缀能表示的最大长度。我同样让判据与写入共用这个常量，避免一处写 65535、另一处写 65536。 */
    private static final int MAX_TWO_BYTE_PREFIX_VALUE = 0xFFFF;

    private final ByteBuf _buffer;

    public MyByteBuffer(ByteBuf _buffer) {
        this._buffer = _buffer;
    }

    public MyByteBuffer(byte[] bytes) {
        this._buffer = Unpooled.wrappedBuffer(bytes);
    }

    public MyByteBuffer(int initCapacity, int maxCapacity) {
        this._buffer = Unpooled.directBuffer(initCapacity, maxCapacity);
    }

    /**
     * 用给定分配器建一个「初始容量 {@code initCapacity}、上限 {@code maxCapacity}」的缓冲。
     * <p>
     * <b>为什么需要这个重载</b>（2026-12-04）：会话级上行累积器过去固定用 {@code Unpooled.directBuffer}，
     * 于是每条连接都吃非池化堆外内存。改用 Channel 自己的分配器（{@code channel.alloc()}）之后，
     * 缓冲可以复用池里已经分配过的内存，关闭时 {@code release()} 也归还给池。
     * <p>
     * 边界：{@code maxCapacity} 只是<b>天花板</b>，实际内存按写入量增长；初始仍只分配 {@code initCapacity}。
     */
    public MyByteBuffer(ByteBufAllocator alloc, int initCapacity, int maxCapacity) {
        this._buffer = alloc.buffer(initCapacity, maxCapacity);
    }

    public MyByteBuffer(int initCapacity, boolean useDirectBuffer) {
        this(useDirectBuffer ? Unpooled.directBuffer(initCapacity) : Unpooled.buffer(initCapacity));
    }

	// ========== 自定义方法 ==========
    /**
     * 从当前读指针读取一个「长度前缀 + UTF-8 字符串」字段。
     * <p>
     * 定位：协议层公共解码入口；调用方必须与写入侧使用<b>同一个</b> {@code prefixLength}。
     * <p>
     * 边界：{@code prefixLength} 我只支持 1（无符号 byte，上限 255 字节）、2（无符号 short，上限 65535 字节）、
     * 4（int）；其他值抛 {@link IllegalArgumentException}。前缀值为 0 表示空串。
     * 可读字节不足以容纳整个字段时抛 {@link BufferUnderflowException}，且读指针不回退 ——
     * 我特意让它在读取之前校验，好让切包逻辑能把数据留在缓冲区里等后续分片。
     * <p>
     * 并发约定：本类无内部可变状态，线程安全性取决于传入的底层 {@link ByteBuf}。
     *
     * @param prefixLength 长度前缀占用的字节数，取值 1、2 或 4
     * @return 读出的字符串；前缀值为 0 时返回空串
     */
    public String getPrefixedString(int prefixLength) {
        return getPrefixedString(_buffer, prefixLength);
    }

    /**
     * 预估「长度前缀 + UTF-8 字符串」字段占用的字节数，用于写入前分配缓冲区。
     * <p>
     * 边界：按 {@code prefixLength} 固定占用宽度计算，<b>不</b>校验字符串是否超出前缀可表示范围；
     * 超出时由 {@link #putPrefixedString(ByteBuf, String, int)} 抛 {@link IllegalArgumentException}，
     * 所以我算出的值只在写入成功时有效 —— 调用方不要把它的返回值当成「一定能写进去」。
     *
     * @param prefixLength 长度前缀占用的字节数，取值 1、2 或 4
     * @param value        待写入的字符串
     * @return 该字段写入后的总字节数
     */
    public static int estimatePrefixedStringSize(int prefixLength, String value) {
        return ByteBufUtil.utf8Bytes(value) + prefixLength;
    }

    /**
     * 判断「长度前缀 + 数据」是否已完整到达（不移动读指针），供切包逻辑使用。
     * <p>
     * 前缀宽度由 {@code prefixLength} 决定（1/2/4）。
     * 长度为负说明长度字段被污染（只有 4 字节前缀可能读出负数），我把它当数据损坏而不是「包还没到」：
     * 这时必须抛异常，返回 false 只会让上层一直等下去 —— 现象是「连接活着但一条消息都不处理」，
     * 没有任何日志，比抛异常难查得多。
     *
     * @param prefixLength 长度前缀占用的字节数，取值 1、2 或 4
     * @return 数据完整返回 {@code true}；前缀本身都没到齐返回 {@code false}
     */
    private static boolean prefixedDataAvailable(ByteBuf byteBuf, int prefixLength) {
        int readableBytes = byteBuf.readableBytes();
        if (readableBytes < prefixLength) {
            return false;
        }
        int dataLength = switch (prefixLength) {
            case PREFIX_LENGTH_ONE_BYTE -> byteBuf.getUnsignedByte(byteBuf.readerIndex());
            case PREFIX_LENGTH_TWO_BYTES -> byteBuf.getUnsignedShort(byteBuf.readerIndex());
            case PREFIX_LENGTH_FOUR_BYTES -> byteBuf.getInt(byteBuf.readerIndex());
            default -> throw new IllegalArgumentException(String.format("prefixLength: %d", prefixLength));
        };
        if (dataLength < 0) {
            throw new RuntimeException(String.format("dataLength:%d", dataLength));
        }
        return readableBytes - prefixLength >= dataLength;
    }

    /**
     * 向 {@link ByteBuf} 追加一个「长度前缀 + UTF-8 字符串」字段（写入位置为 writerIndex）。
     * <p>
     * 定位：协议层公共编码入口；{@code prefixLength} 决定长度前缀的宽度，也必须被读侧原样使用。
     * <ul>
     *   <li>1：写 1 字节长度，字符串 UTF-8 字节数 &gt; 255 时抛 {@link IllegalArgumentException}；</li>
     *   <li>2：写 2 字节长度，字符串 UTF-8 字节数 &gt; 65535 时抛 {@link IllegalArgumentException}；</li>
     *   <li>4：写 4 字节长度，不校验上限（受 {@link Integer#MAX_VALUE} 限制）。</li>
     * </ul>
     * 空串统一写成长度 0、不写内容，读侧据此还原成空串 —— 我特意让空串与「前缀为 0」是同一个表示，
     * 否则读侧要多一个「长度 0 到底是空串还是缺失」的判断题。
     * <p>
     * 并发约定：无内部状态；对同一 {@link ByteBuf} 的并发写由调用方负责互斥。
     *
     * @param byteBuf      目标缓冲区
     * @param value        待写入的字符串，不可为 {@code null}（{@link ByteBufUtil#utf8Bytes} 会 NPE）
     * @param prefixLength 长度前缀占用的字节数，取值 1、2 或 4
     */
    public static void putPrefixedString(ByteBuf byteBuf, String value, int prefixLength) {
        int dataLength = ByteBufUtil.utf8Bytes(value);
        switch (prefixLength) {
            case PREFIX_LENGTH_ONE_BYTE -> {
                if (dataLength > MAX_ONE_BYTE_PREFIX_VALUE) {
                    throw new IllegalArgumentException(String.format("The specified string=%s is too long.", value));
                }
                if (value.isEmpty()) {
                    byteBuf.writeByte(0);
                } else {
                    byteBuf.writeByte(dataLength);
                    byteBuf.writeCharSequence(value, CHAR_SET);
                }
            }
            case PREFIX_LENGTH_TWO_BYTES -> {
                if (dataLength > MAX_TWO_BYTE_PREFIX_VALUE) {
                    throw new IllegalArgumentException(String.format("The specified string=%s is too long.", value));
                }
                if (value.isEmpty()) {
                    byteBuf.writeShort(0);
                } else {
                    byteBuf.writeShort(dataLength);
                    byteBuf.writeCharSequence(value, CHAR_SET);
                }
            }
            case PREFIX_LENGTH_FOUR_BYTES -> {
                // 4 字节前缀我不设上限：原实现把这里的上限校验整段注释掉了，我保持「不校验」的行为。
                // 注释掉的代码不可执行、也不表达任何约束，所以我直接删掉，只留这条说明。
                if (value.isEmpty()) {
                    byteBuf.writeInt(0);
                } else {
                    byteBuf.writeInt(dataLength);
                    byteBuf.writeCharSequence(value, CHAR_SET);
                }
            }
            default -> throw new IllegalArgumentException(String.format("prefixLength: %d", prefixLength));
        }
    }

    /**
     * 向本缓冲区追加一个「长度前缀 + UTF-8 字符串」字段，语义与
     * {@link #putPrefixedString(ByteBuf, String, int)} 相同。
     * 我加这个重载，是为了让调用点少传一次 {@code ByteBuf}：绝大多数写入都落在"本缓冲区"上。
     *
     * @param value        待写入的字符串
     * @param prefixLength 长度前缀占用的字节数，取值 1、2 或 4
     * @return 本对象，便于链式调用
     */
    public MyByteBuffer putPrefixedString(String value, int prefixLength) {
        MyByteBuffer.putPrefixedString(_buffer, value, prefixLength);
        return this;
    }

    /**
     * {@link #getPrefixedString(int)} 的实现体，额外用于按 {@link ByteBuf} 直接解码的场景。
     * <p>
     * 数据不完整时抛 {@link BufferUnderflowException} 且不消费任何字节（我把校验放在读取之前），
     * 调用方据此把数据留在缓冲区里等待后续分片。
     */
    private static String getPrefixedString(ByteBuf byteBuf, int prefixLength) {
        if (!prefixedDataAvailable(byteBuf, prefixLength)) {
            throw new BufferUnderflowException();
        }
        int fieldSize = switch (prefixLength) {
            case PREFIX_LENGTH_ONE_BYTE -> byteBuf.readUnsignedByte();
            case PREFIX_LENGTH_TWO_BYTES -> byteBuf.readUnsignedShort();
            case PREFIX_LENGTH_FOUR_BYTES -> byteBuf.readInt();
            default -> throw new IllegalArgumentException(String.format("prefixLength: %d", prefixLength));
        };
        if (fieldSize == 0) {
            return "";
        }
        return byteBuf.readCharSequence(fieldSize, CHAR_SET).toString();
    }

    public ByteBuf buf() {
        return _buffer;
    }

	public int position() {
		return _buffer.readerIndex();
	}

	public OutputStream toOutputStream() {
		return toOutputStream(_buffer);
	}

	/**
	 * 把 {@link ByteBuf} 包装成只写 {@link OutputStream}，写入位置是 writerIndex（追加语义）。
	 * <p>
	 * 定位：给 protobuf 的 {@code MessageLite.writeTo(OutputStream)} 这类只认 OutputStream 的接口用。
	 * <p>
	 * 关键约束：{@link OutputStream#write(int)} 的约定是「写 1 个字节」，
	 * 所以内部必须用 {@code writeByte}；用 {@code writeInt} 会把 1 字节撑成 4 字节，报文直接写坏。
	 * 我写这条注释是因为它<b>编译得过、也跑得过</b>，只是对端解不出来。
	 */
	public static OutputStream toOutputStream(ByteBuf byteBuf) {
		return new OutputStream() {
			@Override
			public void write(int b) {
				byteBuf.writeByte(b);
			}

			@Override
			public void write(byte[] b, int off, int len) {
				byteBuf.writeBytes(b, off, len);
			}
		};
	}

	/**
	 * 把 {@link ByteBuf} 包装成只读 {@link InputStream}，读取位置是 readerIndex（消费语义）。
	 * <p>
	 * 边界：不支持 {@code mark}/{@code reset}（{@link InputStream} 的默认实现只在自身记一个索引，
	 * 与底层 ByteBuf 的 readerIndex 无关，reset 会抛 IOException）；读尽后返回 -1。
	 * 我没有实现它们，是因为「两个位置各自记账」这件事本身就会让人误判 —— 与其做一半，不如明确不支持。
	 */
	public static InputStream toInputStream(ByteBuf byteBuf) {
		return new InputStream() {
			@Override
			public int read() {
				// readByte() 返回 byte，0x80..0xFF 会符号扩展成负数，调用方按 -1(EOF) 处理就会提前收尾，
				// 所以我必须 & 0xFF 还原成 0..255。
				return byteBuf.readableBytes() > 0 ? byteBuf.readByte() & 0xFF : -1;
			}

			@Override
			public int read(byte[] b, int off, int len) {
				int readableBytes = byteBuf.readableBytes();
				if (readableBytes <= 0) {
					return -1;
				}
				// 原实现是 if (readableBytes < len) readableBytes = len;（取了较大值），
				// 剩余字节不足 len 时会按 len 去读，直接 IndexOutOfBoundsException；我改成取较小值。
				int toRead = Math.min(readableBytes, len);
				byteBuf.readBytes(b, off, toRead);
				return toRead;
			}
		};
	}

	public int remaining() {
		return _buffer.readableBytes();
	}

    public byte get() {
        return _buffer.readByte();
    }

    public long getLong() {
        return _buffer.readLong();
    }

    public double getDouble() {
        return _buffer.readDouble();
    }

    /**
     * 从当前 readerIndex 起复制 {@code length} 个字节，<b>不</b>推进读指针。
     * <p>
     * 注意与 {@link #get()} / {@link #getInt()} 的差异：那几个是「读取」（消费），本方法是「窥视」（不消费）。
     * 现有调用方都按窥视使用（例如 {@code CmdPbResponse} 取 {@code readableBytes()} 个字节拼响应），
     * 所以我保持原语义、只把差异写明 —— 名字确实容易读成 read，但我改名的代价比写清注释大。
     *
     * @param length 要复制的字节数，超过 {@link #readableBytes()} 会抛 IndexOutOfBoundsException
     */
    public byte[] getByteArray(int length) {
        byte[] result = new byte[length];
        ByteBuf buffer = this._buffer;
        buffer.getBytes(buffer.readerIndex(), result, 0, length);
        return result;
    }

    public int getWriterIndex() {
        return _buffer.writerIndex();
    }

    public int getInt() {
        return _buffer.readInt();
    }

    public MyByteBuffer writeCharSequence(String value, Charset charset) {
        this._buffer.writeCharSequence(value, charset);
        return this;
    }

    public MyByteBuffer compact() {
        this._buffer.discardSomeReadBytes();
        return this;
    }

    public int capacity() {
        return _buffer.capacity();
    }

    public int readableBytes() {
        return _buffer.readableBytes();
    }

    public MyByteBuffer resetReaderIndex() {
        this._buffer.resetReaderIndex();
        return this;
    }

    public MyByteBuffer readRangeCopied(int length) {
        ByteBuf result = Unpooled.buffer(length);
        this._buffer.readBytes(result, length);
        return new MyByteBuffer(result);
    }

    /**
     * 从当前 readerIndex 起把 {@code length} 个字节复制进<b>池化堆缓冲</b>，并推进读指针。
     * <p>
     * <b>为什么用 {@code heapBuffer} 而不是 {@code directBuffer}</b>：{@code AbstractCmdPbRequest}
     * 调 {@code input.array()} 解析 PB 载荷，要求 {@code hasArray() == true}；池化堆缓冲满足这条前提，
     * 同时避免每帧一次非池化 {@code byte[]} 分配。
     * <p>
     * <b>所有权</b>：返回的 {@code MyByteBuffer} 独占新缓冲，调用方（或其交给的 handler）必须
     * {@code release()} 一次；切帧切到池化后，漏 release 从"多一次 GC"升级为"池泄漏"。
     */
    public MyByteBuffer readRangePooled(ByteBufAllocator alloc, int length) {
        ByteBuf result = alloc.heapBuffer(length);
        this._buffer.readBytes(result, length);
        return new MyByteBuffer(result);
    }

    public MyByteBuffer markReaderIndex() {
        this._buffer.markReaderIndex();
        return this;
    }

    public MyByteBuffer put(ByteBuf src) {
        this._buffer.writeBytes(src);
        return this;
    }

    public MyByteBuffer putByte(int b) {
        this._buffer.writeByte(b);
        return this;
    }

    public MyByteBuffer putShort(int b) {
        this._buffer.writeShort(b);
        return this;
    }

    public MyByteBuffer putInt(int b) {
        this._buffer.writeInt(b);
        return this;
    }

    public byte[] array() {
        return _buffer.array();
    }

    /**
     * 底层数组相对 {@link #array()} 起始位置的偏移量（即 {@code ByteBuf.arrayOffset()}）。
     * <p>
     * 池化堆缓冲的容量来自 Arena 切块，{@code arrayOffset()} 通常<b>不为 0</b>；
     * 用 {@code array()} 做零拷贝切片时必须把本偏移加到 {@link #position()} 上，
     * 否则读到的载荷会从错误字节开始（{@code UnpooledHeapByteBuf} 恰好恒为 0，所以以前没暴露）。
     */
    public int arrayOffset() {
        return _buffer.arrayOffset();
    }


    public boolean release() {
        return this._buffer.release();
    }

	@Override
	public String toString() {
        byte[] result = getByteArray(this._buffer.readableBytes());
        return Arrays.toString(result);
    }


}