package com.zyd.game.gameserver.user.item;

/**
 * <b>同一个 {@code commandId} 换了载荷</b>：命令身份被复用，但内容不同。
 *
 * <h2>为什么必须拒绝而不是「按新的写」</h2>
 * 幂等键的意义是「这条命令的资产结果只发生一次」。同一个 id 再来一次、内容却变了，
 * 说明调用方把「命令身份」当成了「一次尝试的 id」（例如拿 traceId 当 commandId）。
 * 两种处置都会出事：
 * <ul>
 *   <li>按新的写 → 一条历史命令的资产结果被另一份意图取代，账对不上；</li>
 *   <li>当重放忽略 → 调用方以为新的意图生效了，实际没有。</li>
 * </ul>
 * 所以只能明确失败，由调用方换一个 commandId 重新提交（那才是新命令）。
 *
 * <p><b>并发</b>：不可变。
 */
public final class ItemCommandConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String commandId;

    public ItemCommandConflictException(String commandId, String message) {
        super(message);
        this.commandId = commandId;
    }

    /** 冲突的命令 id（排查时按它去查流水）。 */
    public String commandId() {
        return commandId;
    }
}
