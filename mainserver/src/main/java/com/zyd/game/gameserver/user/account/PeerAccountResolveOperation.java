package com.zyd.game.gameserver.user.account;

import java.util.LinkedHashMap;
import java.util.Map;

import com.zyd.game.gameserver.constant.IdGeneratorNames;
import com.zyd.game.gameserver.id.IdGeneratorProvider;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.AccountDAO;
import com.zyd.game.gameserver.user.ChannelDAO;
import com.zyd.game.gameserver.user.idcard.IdCardUtil;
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
                return existingAccount(existing, request);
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
                            + request.channelId());
                }
                return existingAccount(winner, request);
            }
            boolean created = ensureAccountRows(accountId, request);
            MainLogger.userLog.info("<PeerAccountResolveOperation> 解析账号完成：accountId={} channelId={} created={}",
                    accountId, request.channelId(), created);
            return reply(accountId, created);
        }

        private static AccountResolveReply existingAccount(long accountId, AccountResolveRequest request) {
            // 上一次可能在渠道映射提交后、账号主体写入前失败；幂等补齐，不能把它当完整老账号。
            // created 仍为 false：渠道映射此前已存在，firstLogin 表示首次渠道注册而非本次补行。
            ensureAccountRows(accountId, request);
            return reply(accountId, false);
        }

        /** @return 账号主体是否本次创建；accountdata 始终幂等补齐。 */
        private static boolean ensureAccountRows(long accountId, AccountResolveRequest request) {
            boolean created = AccountDAO.selectAccount(AccountDAO.router(), accountId) == null;
            if (created) {
                if (request == null) {
                    throw new IllegalStateException("渠道映射指向缺失的账号主体，缺少原渠道身份，拒绝猜测补建：accountId="
                            + accountId);
                }
                AccountDAO.insertAccount(AccountDAO.router(), accountId, null, 0, request.channelId(),
                        request.thirdAccount(), "");
                if (AccountDAO.selectAccount(AccountDAO.router(), accountId) == null) {
                    throw new IllegalStateException("账号主体写入后仍读取不到：accountId=" + accountId);
                }
            }
            AccountDAO.insertAccountData(AccountDAO.router(), accountId);
            return created;
        }

        private static AccountResolveReply reply(long accountId, boolean created) {
            String idCard = AccountDAO.selectIdCard(AccountDAO.router(), accountId);
            boolean hadAuth = IdCardUtil.isIdCardRight(idCard);
            boolean adult = hadAuth && IdCardUtil.isAdult(new java.util.Date(), idCard);
            return new AccountResolveReply(accountId, created, hadAuth, adult);
        }
    }
}
