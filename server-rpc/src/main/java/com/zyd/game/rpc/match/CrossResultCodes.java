package com.zyd.game.rpc.match;

/**
 * 跨服匹配 / 房间应答的机器可读结果码（{@code MatchJoinReply}、{@code MatchCancelReply}、
 * {@code RoomCreateReply}、{@code RoomEnterReply}、{@code RoomCommandReply}、{@code RoomTicketEnterReply} 共用）。
 *
 * <p><b>为什么集中在这里</b>：这些码会同时出现在跨服单元（产出）、游戏服（映射成客户端错误码）、
 * 单测（断言）里；各写一份字面量，改一个拼写或漏一处就会在运行期变成「未知结果码」。
 * 放在 {@code server-rpc} 的契约包下，两侧都依赖同一份常量。
 */
public final class CrossResultCodes {

    /** 成功。 */
    public static final String OK = "OK";

    /** 路由 / 租约代次已不是本节点：调用方应刷新路由后重试。 */
    public static final String NOT_OWNER = "NOT_OWNER";

    /** 房间不存在（或已随切主 / 重启丢失）。 */
    public static final String ROOM_NOT_FOUND = "ROOM_NOT_FOUND";

    /** 请求参数非法。 */
    public static final String INVALID_ARGUMENT = "INVALID_ARGUMENT";

    /** 不在房间内（离开时）。 */
    public static final String NOT_IN_ROOM = "NOT_IN_ROOM";

    /** 当前房间阶段不允许该操作（准备 / 取消准备时）。 */
    public static final String ILLEGAL_PHASE = "ILLEGAL_PHASE";

    /** 命令执行异常。 */
    public static final String COMMAND_FAILED = "COMMAND_FAILED";

    /** 房间忙（邮箱满 / 运行时关闭 / 转发失败）。 */
    public static final String ROOM_BUSY = "ROOM_BUSY";

    /** 匹配队列/票据存储不可用。 */
    public static final String MATCH_STORE_UNAVAILABLE = "MATCH_STORE_UNAVAILABLE";

    /** 一次性房间票据已被消费（重放）。 */
    public static final String TICKET_REPLAYED = "TICKET_REPLAYED";

    /** 一次性房间票据已过期。 */
    public static final String TICKET_EXPIRED = "TICKET_EXPIRED";

    /** 票据不存在 / 格式非法。 */
    public static final String TICKET_INVALID = "TICKET_INVALID";

    /** 本部署未接票据存储（或票据存储不可用）。 */
    public static final String TICKET_UNAVAILABLE = "TICKET_UNAVAILABLE";

    private CrossResultCodes() {
    }
}
