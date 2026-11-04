package com.zyd.game.engine.api.message.cmd;

import com.zyd.game.protobuf.support.ProtobufMessage;

/**
 * Protobuf 扩展请求消息接口：我把它抽成接口，好让 cmd 的解析方式（PB / JSON）可替换。
 * <p>
 * 我要求实现类自己解析 cmd 与载荷：cmd 前缀宽度随格式变化（见 {@code CmdPayloadFormat}），接口不该假设。
 * <p>
 * 具体监听器 {@code CmdPbRequestListener} 在 engine 运行时模块。
 *
 * @see CmdRequest
 */
public interface CmdPbRequest {

	/** 消息类型。我把它留在接口上，是因为分帧层要用它判断"这条该交给谁"。 */
	byte getMessageType();

	/** 命令字。我用它路由到业务监听器，所以它必须与客户端发来的 cmd 逐字相同。 */
	String getCmd();

	/** 按类名反序列化。我要求类名由 cmd 映射得到，而不是从载荷里读 —— 载荷是客户端可控的。 */
	ProtobufMessage toProtobufMessage(String msgClsName);

}