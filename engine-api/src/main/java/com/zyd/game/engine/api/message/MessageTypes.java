package com.zyd.game.engine.api.message;

/**
 * 消息类型常量：我把协议里那 1 字节的取值集中在这里，它是<b>字节契约</b>，只增不改。
 * <p>
 * 消息格式：[4字节长度][1字节类型][消息体]
 * <p>
 * 类型值对应关系：
 * <ul>
 *   <li>0 - DEMO（演示）</li>
 *   <li>1 - ADMIN（管理员命令）</li>
 *   <li>2 - EXTENSION_PROTOBUF_WITHOUT_SEQ（无序号Protobuf扩展）</li>
 *   <li>3 - PING_PONG（心跳）</li>
 *   <li>4 - EXTENSION_PROTOBUF_WITH_SEQ（带序号Protobuf扩展）</li>
 *   <li>100 - BENCH_MARK（基准测试）</li>
 *   <li>101 - UDP_CLAIM（UDP 会话认领）</li>
 *   <li>102 - UDP_CLAIM_ACK（UDP 会话认领应答）</li>
 * </ul>
 * <p>
 * <b>我把 100 起划成"内部段"</b>（不是业务消息类型）：{@code BENCH_MARK} 只在响应侧被
 * {@code engine-demo} 的演示消息用到，{@code UDP_CLAIM} / {@code UDP_CLAIM_ACK} 则是
 * <b>会话层</b>的握手，由 {@code UdpInboundHandler} 在通用分帧<b>之前</b>处理
 * （它<b>不进</b> {@code EMessageHandler} 那张处理器表 —— 那张表是按 byte 索引、
 * 长度 = 最大类型 + 1，把 101 写进去会白撑 97 个空槽，而放外面则连类型都不用注册）。
 * <p>
 * <b>我要求业务消息类型不要取 100 以上的值</b>：那一整段留给引擎自己，撞了就得换线格式。
 *
 * @see #ADMIN 等常量的取值；处理器表在 engine 运行时模块的 {@code handler.EMessageHandler}
 */
public class MessageTypes {
	
		public static final byte DEMO = 0;   // 我给示例处理器留的演示类型
		public static final byte ADMIN = 1;   // admin 通道：我把鉴权放在这一条上
		public static final byte EXTENSION_PROTOBUF_WITHOUT_SEQ = 2;   // 扩展 PB，帧内不带序号
		public static final byte PING_PONG = 3;   // 心跳：我让它走同步处理器，因为它必须最快
		public static final byte EXTENSION_PROTOBUF_WITH_SEQ = 4;   // 扩展 PB，帧内带 4 字节序号
		public static final byte BENCH_MARK = 100;   // 我把它放进内部段：只有压测的演示消息用它

	/**
	 * UDP 会话认领帧：{@code [4字节长度][本类型][1字节版本][16字节 token]}，我把它定成 22 字节，
	 * <b>独占一个数据报</b>。
	 * <p>
	 * <b>为什么用 101 而不是 5</b>：认领是<b>会话层</b>的东西、不是业务消息；放在内部段里
	 * 既不会与将来的业务类型号冲突，也读得出"它不走处理器表"。
	 * 长度与形状见 {@code UdpClaimRegistry.CLAIM_FRAME_BYTES}。
	 */
	public static final byte UDP_CLAIM = 101;

	/**
	 * UDP 会话认领应答：{@code [4字节长度][本类型][1字节结果码]}，我把它定成 6 字节。
	 * <p>
	 * <b>它必须小于认领帧</b>（6 &lt; 22）：这样"收到一个认领帧、回一个应答"的
	 * 反射放大系数 &lt; 1（负放大），伪造源地址的人刷不出流量。反过来若应答更大，
	 * 这就成了一个反射放大器。
	 */
	public static final byte UDP_CLAIM_ACK = 102;

	/**
	 * 压缩外层（帧压缩 S1，2026-12-09）：帧体是
	 * {@code [1字节内层类型][4字节解压后长度][Deflate 压缩数据]}，见
	 * {@code game-platform/engine/docs/07-frame-compression.md}。
	 * <p>
	 * <b>它不是业务类型，也不进处理器表</b>：与 {@link #UDP_CLAIM} 同一处置 —— 在<b>通用分帧之后、
	 * 派发之前</b>由 {@code AbstractInboundHandler} 拆开，然后按内层类型正常派发。
	 * 把它写进 {@code EMessageHandler} 那张表会白撑约 100 个空槽（表长 = 最大类型 + 1）。
	 * <p>
	 * <b>为什么现在只做"入站解压"</b>：出站压缩要客户端先支持，而"响应跟随请求"让服务端可以先上线 ——
	 * 客户端不发 103 时行为与改造前<b>逐字节一致</b>。
	 */
	public static final byte COMPRESSED_ENVELOPE = 103;

}