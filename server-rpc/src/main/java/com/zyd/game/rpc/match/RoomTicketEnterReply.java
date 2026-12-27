package com.zyd.game.rpc.match;

/**
 * 凭票据进入跨服房间的结果。
 *
 * @param joined     是否进房 / 重连成功
 * @param seat       座位号；失败时为 -1
 * @param resultCode 机器可读结果码：成功 {@code OK}；失败如 {@code TICKET_REPLAYED} /
 *                   {@code TICKET_EXPIRED} / {@code TICKET_INVALID} / {@code TICKET_UNAVAILABLE} /
 *                   {@code NOT_OWNER} / {@code ROOM_NOT_FOUND} / {@code ROOM_FULL}
 * @param roomId     票据绑定的房号（消费成功且票据字段合法时回填；未消费时为空串）
 * @param leaseEpoch 票据绑定的租约代次（未消费时为 0）
 */
public record RoomTicketEnterReply(boolean joined, int seat, String resultCode, String roomId, long leaseEpoch) {

    /** 失败应答（未绑定房号 / 代次）。 */
    public static RoomTicketEnterReply rejected(String resultCode) {
        return new RoomTicketEnterReply(false, -1, resultCode, "", 0L);
    }
}
