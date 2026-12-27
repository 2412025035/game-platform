/**
 * <b>一次性房间票据</b>：路径 B（客户端直连跨服网关）与跨服房间入口委托使用的一次性入场凭证。
 *
 * <p><b>职责边界</b>：{@link RoomTicket} 定义票据字段与 protobuf 线格式
 * （{@code proto/com/zyd/game/crossserver/ticket/room_ticket.proto}）；
 * {@link RoomTicketStore} 用 Redis {@code GETDEL} 做一次性消费，
 * 把「重放」「过期」「载荷损坏」「Redis 不可用」分成四种结论。
 *
 * <p><b>为什么在 server-rpc 而不是 crossserver / misc</b>：签发方是游戏服
 * （{@code mainserver} 的 {@code MatchFlowService}），消费方是跨服入口（{@code ddz-room}），
 * 两侧都必须能引用同一份字段与编解码定义。放 crossserver 会让游戏服反向依赖跨服（模块边界红线）；
 * 放 misc 会把 protobuf 带进 misc 的运行期 classpath，违反 {@code MiscClasspathIsolationTest}
 * 守的「misc 不引协议库」边界。server-rpc 本就是跨进程线格式与契约的共享层，两侧都已依赖它。
 *
 * <p><b>签发方与消费方</b>：游戏服认识玩家会话，负责签发；跨服入口不认识会话，
 * 只认 Redis 里那张票与票里的租约代次。路径 A（经游戏服转发）继续用 {@code leaseEpoch} 校验，
 * 不消费一次性票。
 *
 * <p><b>不做什么</b>：不实现直连网关、不决定灰度规则（均属后续独立规划），
 * 也不在 Java 侧生成 proto 类（运行期从 {@code .ds} 动态读描述符）。
 */
package com.zyd.game.rpc.ticket;
