package com.zyd.game.gameserver.user.settlement;

/**
 * 同一个 {@code (roundId, userId)} 被写入了两次。
 *
 * <p><b>为什么不折成「重复，忽略」</b>：能走到这里说明判重查询之后、写入之前又有一份并发进来了
 * —— 那时积分可能已经被加过两次。把它当正常重复咽下去，等于把一次真实的双写藏起来。
 * 调用方（入站处理器）拿到它要<b>回查</b>并如实回 {@code DUPLICATE}，同时这条异常进日志供对账。
 */
public final class SettlementRecordConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String roundId;

    private final long userId;

    public SettlementRecordConflictException(String roundId, long userId, String message) {
        this(roundId, userId, message, null);
    }

    public SettlementRecordConflictException(String roundId, long userId, String message, Throwable cause) {
        super(message, cause);
        this.roundId = roundId;
        this.userId = userId;
    }

    public String roundId() {
        return roundId;
    }

    public long userId() {
        return userId;
    }
}
