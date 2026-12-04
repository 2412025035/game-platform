package com.zyd.game.engine.transport.tcp;

import com.zyd.game.engine.session.SessionImpl;
import io.netty.channel.Channel;

/**
 * TCP会话实现，直接使用Netty Channel进行消息读写。
 *
 * @see SessionImpl
 * @see TcpChannelInitializer
 */
public class TCPSessionImpl extends SessionImpl {
    TCPSessionImpl(Channel channel, int inBufferMaxCapacity) {
        super(channel, null, inBufferMaxCapacity);
    }
}