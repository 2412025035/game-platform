package com.zyd.game.engine.message.cmd;

import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;
import com.zyd.game.protobuf.support.ProtobufMessage;

/**
 * {@code cmd → 下行消息类} 的<b>唯一</b>查询点。
 * <p>
 * <b>为什么要有这个类</b>：这段"查映射 → 建消息 → 把请求字段整体复制进去"的逻辑
 * 原来在 4 个响应类里各写了一遍，四处都是同一句：
 * <pre>{@code
 * String msgClsName = ProtobufMappingPool.instance.getMsgClsName(RESPONSE, cmd);
 * if (msgClsName == null) { throw new NullPointerException("NOT EXIST cmd2Msg mapping! cmd=" + cmd); }
 * this.msg = ProtobufMessage.create(msgClsName).putAll(msg);
 * }</pre>
 * 重复本身不是最大的问题，问题是<b>失败方式</b>：抛的是无上下文的
 * {@link NullPointerException}，堆栈指向这一行，看不出"是 cmd 写错了、还是映射文件没加载、
 * 还是上下行搞反了"。排查方向很容易被引到协议解析上。
 * <p>
 * 现在只有一处查询、一处报错，并且错误信息里带上 cmd 与三条常见原因。
 */
final class CmdPbMessageMapping {

	private CmdPbMessageMapping() {
	}

	/**
	 * 按 cmd 查出下行消息类，建出可写消息，并把 {@code source} 的字段整体复制进去。
	 *
	 * @param cmd    命令字（路由键），大小写敏感
	 * @param source 业务侧填好字段的响应消息
	 * @return 按协议描述符建出的、已填好字段的消息
	 * @throws IllegalStateException cmd 在映射里没有对应的下行消息
	 */
	static ProtobufMessage newResponseFrom(String cmd, Message source) {
		String msgClsName = ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE, cmd);
		if (msgClsName == null) {
			throw new IllegalStateException("cmd 没有对应的下行消息定义: cmd=" + cmd
					+ "；请依次确认：(1) cmd 大小写是否写对（例如 0_A 不是 0_a）；"
					+ "(2) proto_mapping.xml 里这个 cmd 有没有 <resp> 条目（不能只有 <req>）；"
					+ "(3) 映射文件是否已加载（启动日志里的 ProtoMappingPath）。");
		}
		return ProtobufMessage.create(msgClsName).putAll(source);
	}

}
