package com.zyd.game.gameserver.user.account;

import java.util.LinkedHashMap;
import java.util.Map;

import com.zyd.game.gameserver.constant.IdGeneratorNames;
import com.zyd.game.gameserver.id.IdGeneratorProvider;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.AccountDAO;
import com.zyd.game.gameserver.user.ChannelDAO;
import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.AccountContract;
import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.AccountResolveRequest;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.gameserver.peer.PeerOperations;

/**
 * <b>入站操作 {@code account.resolveOrCreate}</b>：渠道身份 → 账号 id。
 *
 * <h2>为什么先写渠道映射、再写账号行</h2>
 * 渠道映射表的主键 {@code (ChannelId, ThirdAccount)} 是<b>唯一性来源</b>。
 * 先抢这把「锁」（{@code INSERT IGNORE}）：
 * <ul>
 *   <li>抢到（影响行数 1）→ 这次是作者，接着写 account / accountdata；</li>
 *   <li>没抢到（0）→ 别的进程/线程刚建过，<b>丢弃自己生成的 id 并回读</b>。
 *       不能继续写账号行，否则会留下一个永远没人引用的孤儿账号。</li>
 * </ul>
 *
 * <h2>失败语义</h2>
 * 参数非法 → {@code REJECTED/BAD_REQUEST}；库异常原样抛（框架折成 {@code FAILED}）。
 * <b>绝不</b>在失败时返回一个新 id 假装成功：那会让玩家每次登录都换一个账号。
 *
 * <p><b>并发</b>：无状态；唯一性由存储主键保证，不靠进程内锁（多网关实例部署时必须成立）。
 */
public final class PeerAccountResolveOperation {

    /** 操作名（由契约推导，不手写）。 */
    public static final String OPERATION = AccountCalls.OPERATION_ACCOUNT;

    private PeerAccountResolveOperation() {
    }

    /**
     * 登记入站操作。<b>必须在 {@code PeerService} 启动之前调</b>。
     *
     * @param expectedToken 期望口令；空串 = 不校验
     */
    public static void register(String expectedToken) {
        for (Map.Entry<String, PeerCallHandler> entry : bind(expectedToken).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    static Map<String, PeerCallHandler> bind(String expectedToken) {
        String token = expectedToken == null ? "" : expectedToken.trim();
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(AccountContract.class,
                new ResolveService(), AccountCalls.accountCodecs());
        if (token.isEmpty()) {
            return handlers;
        }
        Map<String, PeerCallHandler> guarded = new LinkedHashMap<>();
        for (Map.Entry<String, PeerCallHandler> entry : handlers.entrySet()) {
            PeerCallHandler delegate = entry.getValue();
            guarded.put(entry.getKey(), call -> {
                if (!token.equals(call.contextOrEmpty("token"))) {
                    throw new PeerCallRejectedException("BAD_TOKEN",
                            "口令不匹配：account.resolveOrCreate 只接受配置里 token 一致的对端");
                }
                return delegate.handle(call);
            });
        }
        return guarded;
    }

    /** 契约实现（包内可见，用例可直接构造）。 */
    static final class ResolveService implements AccountContract {

        @Override
        public AccountResolveReply resolveOrCreate(AccountResolveRequest request) {
            if (request == null) {
                throw new PeerCallRejectedException("BAD_REQUEST", "缺少账号解析请求");
            }
            if (request.thirdAccount() == null || request.thirdAccount().isBlank()) {
                throw new PeerCallRejectedException("BAD_REQUEST", "thirdAccount 不能为空");
            }
            if (request.channelId() < 0) {
                throw new PeerCallRejectedException("BAD_REQUEST", "channelId 不能为负：" + request.channelId());
            }
            Long existing = ChannelDAO.instance.getAccountId(request.channelId(), request.thirdAccount());
            if (existing != null) {
                return new AccountResolveReply(existing, false);
            }
            long accountId = IdGeneratorProvider.instance
                    .getDbIdGenerator(IdGeneratorNames.ACCOUNT_ID_GENERATOR).nextId();
            int inserted = ChannelDAO.instance.insertChannel2Account(request.channelId(), request.thirdAccount(),
                    "", accountId);
            if (inserted == 0) {
                // 竞争失败：别人刚建过。回读并丢弃自己生成的 id（不写任何其它行）。
                Long winner = ChannelDAO.instance.getAccountId(request.channelId(), request.thirdAccount());
                if (winner == null) {
                    // 主键冲突却读不到：不能猜，交给上层重试。
                    throw new IllegalStateException("渠道映射写入被拒（已存在），但回读不到：channelId="
                            + request.channelId() + " thirdAccount=" + request.thirdAccount());
                }
                return new AccountResolveReply(winner, false);
            }
            AccountDAO.insertAccount(AccountDAO.router(), accountId, null, 0, request.channelId(),
                    request.thirdAccount(), "");
            AccountDAO.insertAccountData(AccountDAO.router(), accountId);
            MainLogger.defaultLog.info("<PeerAccountResolveOperation> 新建账号：accountId={} channelId={}",
                    accountId, request.channelId());
            return new AccountResolveReply(accountId, true);
        }
    }
}
