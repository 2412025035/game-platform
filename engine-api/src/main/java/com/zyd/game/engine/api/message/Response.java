package com.zyd.game.engine.api.message;

import com.zyd.game.engine.api.constants.ConfigConst;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;

/**
 * 响应消息抽象基类：我让所有下行消息（服务器→客户端）都继承它，好把分帧逻辑收在一处。
 * <p>
 * 消息序列化格式：[4字节总长度][1字节消息类型][消息体数据]
 * <p>
 * 我用 Netty 的 {@link PooledByteBufAllocator} 分配一个直接内存 {@link ByteBuf}
 * 装下整帧（P1-2 起不再用 {@code CompositeByteBuf} 拼两段缓冲，每帧少 2 次池分配）。
 * <p>
 * 我提醒一句：多接收者场景下要按接收者数量做相应次数的 retain，
 * 以避免引用计数过度释放。
 */
public abstract class Response {

	public Response() {
	}

    final public ByteBuf getData(int numOfRecipients) {
        // P1-2：一次 directBuffer 分配搞定 [4字节总长][1字节类型][消息体]，
        // 不再用 CompositeByteBuf 拼头+体（原来每帧 2 个池化 buffer + 1 个 CompositeByteBuf）。
        int estimateDataLength = this.estimateDataLength();
        ByteBuf output = PooledByteBufAllocator.DEFAULT.directBuffer(
                ConfigConst.MESSAGE_BYTE_NUM_SIZE + ConfigConst.MESSAGE_TYPE_SIZE + estimateDataLength);
        output.writeInt(0); // 占位，写完消息体后回填实际总长
        output.writeByte(getMessageType());
        writeTo(output);
        output.setInt(0, output.writerIndex() - ConfigConst.MESSAGE_BYTE_NUM_SIZE);
        // 注意！我在这里按收件人数 retain：不这么做的话，发给第二个用户时就会过度释放（引用计数先归零）。
        if (numOfRecipients > 1) {
            output.retain(numOfRecipients - 1);
        }
        return output;
	}
	
	abstract public byte getMessageType();
	
	/**
	 * 预估数据部分字节数（不含头部）。我要求子类自己算：它决定一次分配多大，估小了会触发扩容拷贝。
	 * @return this size for estimateDataLength
	 */
	abstract protected int estimateDataLength();

    abstract protected void writeTo(ByteBuf output);

}
