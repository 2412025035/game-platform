package com.zyd.game.engine.handler;

import com.zyd.game.engine.api.handler.MessageHandler;
import com.zyd.game.engine.handler.admin.AdminMessageHandler;
import com.zyd.game.engine.handler.cmd.CmdPbWithSeqMessageHandler;
import com.zyd.game.engine.handler.cmd.CmdPbWithoutSeqMessageHandler;
import com.zyd.game.engine.handler.pingpong.PingPongMessageHandler;

/**
 * 消息处理器类型枚举，定义了服务器支持的所有消息类型及其对应的处理器类。
 * <p>
 * 每种消息类型对应一个唯一的 byte 值（协议中的消息类型字段）：
 * <ul>
 *   <li>ADMIN(1) - 管理员命令消息</li>
 *   <li>CMD_PB_WITHOUT_SEQ(2) - 无序号Protobuf命令消息</li>
 *   <li>PING_PONG(3) - 心跳Ping/Pong消息</li>
 *   <li>CMD_PB_WITH_SEQ(4) - 带序号Protobuf命令消息</li>
 * </ul>
 *
 * @see MessageHandlerFactory
 */
public enum EMessageHandler {
    ADMIN((byte) 1, AdminMessageHandler.class),
    CMD_PB_WITHOUT_SEQ((byte) 2, CmdPbWithoutSeqMessageHandler.class),
    PING_PONG((byte) 3, PingPongMessageHandler.class),
    CMD_PB_WITH_SEQ((byte) 4, CmdPbWithSeqMessageHandler.class),
    ;
    public final byte type;
    public final Class<? extends MessageHandler> clazz;

    EMessageHandler(byte type, Class<? extends MessageHandler> clazz) {
        this.type = type;
        this.clazz = clazz;
    }
}