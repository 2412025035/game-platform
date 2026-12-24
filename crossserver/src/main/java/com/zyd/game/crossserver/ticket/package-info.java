/**
 * <b>房间票据包</b>：路径 B（客户端直连跨服网关）的一次性入场凭证。
 *
 * <p><b>职责边界</b>：{@link RoomTicket} 定义票据字段与 protobuf 线格式
 * （{@code proto/com/zyd/game/crossserver/ticket/room_ticket.proto}）；
 * {@link RoomTicketStore} 用 Redis {@code GETDEL} 做一次性消费，
 * 把「重放」「过期」「载荷损坏」「Redis 不可用」分成四种结论。
 *
 * <p><b>签发方与消费方</b>：游戏服认识玩家会话，负责签发；跨服入口不认识会话，
 * 只认 Redis 里那张票与票里的租约代次。路径 A（经游戏服转发）不需要票据，
 * 因此本包不进房间核心热路径。
 *
 * <p><b>不做什么</b>：不实现直连网关、不决定灰度规则（均属后续独立规划），
 * 也不在 Java 侧生成 proto 类（运行期从 {@code .ds} 动态读描述符）。
 */
package com.zyd.game.crossserver.ticket;
