package com.zyd.game.gameserver.user.settlement;

import java.util.Optional;

import com.zyd.game.gameserver.user.mark.UserMarkDao;
import com.zyd.game.rpc.settlement.SettlementApplyReply;
import com.zyd.game.rpc.settlement.SettlementApplyRequest;

/**
 * <b>结算入账</b>：按 {@code (roundId, userId)} 幂等地把一局的分数变化记进玩家账。
 *
 * <h2>它回答什么问题</h2>
 * 「这一局这个人的分算过了吗？算完之后是多少？」。前者由 {@link SettlementRecordStore} 回答，
 * 后者由 {@link ScoreAccount} 回答。两者都是端口，本类只编排顺序与判重。
 *
 * <h2>顺序：先记身份，再加分</h2>
 * <ol>
 *   <li>按 {@code (userId, roundId)} 查记录：命中 → {@code DUPLICATE}（<b>正常结果</b>）；
 *       同键但分数不同 → {@code REJECTED/COMMAND_CONFLICT}（同一局被换内容复用，是真缺陷）；</li>
 *   <li>写记录（唯一键兜底并发）；写冲突 → 回查并按命中处理，同时如实记一次「并发重复」；</li>
 *   <li>加分，返回累计值。</li>
 * </ol>
 * 为什么不是「先加分再记」：崩溃时前者留下「有记录、分没加」（可对账发现），
 * 后者留下「分加了、没记录」（下次重投会再加一次，不可自愈）。不可自愈的一侧不能留窗口。
 *
 * <h2>为什么不用邮件兜底</h2>
 * 结算是「立刻入账」：邮件把一次结算拆成「送到」与「领取」两次动作，积分就不是实时值了，
 * 而匹配要拿它做评分。邮件通道仍然存在，但那是奖励，不是结算。
 *
 * <p><b>并发</b>：无状态；同一用户的并发由记录唯一键与计数的原子自增兜住。
 */
public final class SettlementService {

    /** 积分账户端口：加分并返回累计值（生产实现见 {@link #USER_MARK_SCORES}）。 */
    public interface ScoreAccount {
        long add(long userId, long delta);
    }

    /**
     * 生产积分账户：用户库计数器里的「总积分」（{@code UserMarkDao} 的 {@code ts}）。
     *
     * <p><b>为什么复用它而不是新开一张表</b>：它本来就是「用户总分」，且与玩家数据同库同分片；
     * 另立一张表只会多一套需要对齐的路由与清理。
     */
    public static final ScoreAccount USER_MARK_SCORES = UserMarkDao::incrTotalScore;

    private final SettlementRecordStore records;

    private final ScoreAccount scores;

    private final java.util.function.LongSupplier nowMillis;

    public SettlementService(SettlementRecordStore records, ScoreAccount scores) {
        this(records, scores, System::currentTimeMillis);
    }

    /** 用例入口：注入时钟。 */
    SettlementService(SettlementRecordStore records, ScoreAccount scores,
                      java.util.function.LongSupplier nowMillis) {
        this.records = records;
        this.scores = scores;
        this.nowMillis = nowMillis;
    }

    /**
     * 入账一份结算（幂等）。
     *
     * @param request 一份「一局一人」的结算
     * @return 结论；重复投递为 {@code DUPLICATE}
     */
    public SettlementApplyReply apply(SettlementApplyRequest request) {
        if (request == null) {
            return SettlementApplyReply.rejected("BAD_REQUEST");
        }
        long userId = request.userId();
        String roundId = request.roundId();

        Optional<SettlementRecordStore.Record> existing = records.find(userId, roundId);
        if (existing.isPresent()) {
            return duplicateOrConflict(existing.get(), request);
        }

        SettlementRecordStore.Record record = new SettlementRecordStore.Record(roundId, userId,
                request.roomId(), request.roomTypeId(), request.seat(), request.scoreDelta(), nowMillis.getAsLong());
        try {
            records.save(record);
        } catch (SettlementRecordConflictException conflict) {
            // 查与写之间又进来一份：唯一键挡住了第二次写入。此时分只可能被加过一次或零次，
            // 不能当「正常重复」咽掉，要回查并让日志留下证据。
            Optional<SettlementRecordStore.Record> raced = records.find(userId, roundId);
            if (raced.isPresent()) {
                return duplicateOrConflict(raced.get(), request);
            }
            throw conflict;
        }

        long total = scores.add(userId, request.scoreDelta());
        return SettlementApplyReply.applied(total);
    }

    private static SettlementApplyReply duplicateOrConflict(SettlementRecordStore.Record existing,
                                                            SettlementApplyRequest request) {
        if (existing.scoreDelta() != request.scoreDelta()) {
            // 同一个 (roundId, userId) 被另一份意图复用：历史结算的结果会被顶替，必须明确拒绝。
            return SettlementApplyReply.rejected("COMMAND_CONFLICT");
        }
        return SettlementApplyReply.duplicate();
    }
}
