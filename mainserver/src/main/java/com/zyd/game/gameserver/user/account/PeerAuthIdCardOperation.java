package com.zyd.game.gameserver.user.account;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.peer.PeerOperations;
import com.zyd.game.gameserver.user.AccountDAO;
import com.zyd.game.gameserver.user.idcard.HttpIdCardValidator;
import com.zyd.game.gameserver.user.idcard.IdCardUtil;
import com.zyd.game.gameserver.user.idcard.IdCardValidator;
import com.zyd.game.gameserver.user.idcard.ValidateResult;
import com.zyd.game.misc.consts.AddictionConst;
import com.zyd.game.misc.consts.CommonConfigKeys;
import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.AuthIdCardContract;
import com.zyd.game.rpc.account.AuthIdCardOutcome;
import com.zyd.game.rpc.account.AuthIdCardReply;
import com.zyd.game.rpc.account.AuthIdCardRequest;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;

/**
 * <b>入站操作 {@code account.authIdCard}</b>：实名核验并写入。
 *
 * <h2>为什么走账号表而不是用户表</h2>
 * 实名发生在选服之前（还没有 userId），且身份证属于账号
 * （{@code accountidcard} 的主键是 {@code AccountId}）。用户行在下一次登录时
 * 由 {@code UserData#updateIdCard} 从账号表同步。
 *
 * <h2>判定顺序（与游戏服内的实名链路一致）</h2>
 * 姓名格式 → 身份证格式 → 是否已实名（幂等返回）→ 第三方核验 → 写入。
 * <b>已实名不覆盖</b>：覆盖等于允许玩家用别人的证件「改实名」。
 *
 * <h2>失败关闭</h2>
 * 只有 {@link ValidateResult#ID_CARD_CORRECT} 算通过；其它一切（含没配核验地址时的
 * {@code VALIDATOR_INNER_ERROR}）都回失败码，<b>绝不</b>落进写入路径。
 *
 * <p><b>不记敏感数据</b>：日志只带 accountId 与结果码，绝不带姓名或身份证号。
 */
public final class PeerAuthIdCardOperation {

    /** 操作名（由契约推导，不手写）。 */
    public static final String OPERATION = AccountCalls.OPERATION_AUTH_ID_CARD;

    private PeerAuthIdCardOperation() {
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
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(AuthIdCardContract.class,
                new AuthService(), AccountCalls.authIdCardCodecs());
        if (token.isEmpty()) {
            return handlers;
        }
        Map<String, PeerCallHandler> guarded = new LinkedHashMap<>();
        for (Map.Entry<String, PeerCallHandler> entry : handlers.entrySet()) {
            PeerCallHandler delegate = entry.getValue();
            guarded.put(entry.getKey(), call -> {
                if (!token.equals(call.contextOrEmpty("token"))) {
                    throw new PeerCallRejectedException("BAD_TOKEN",
                            "口令不匹配：account.authIdCard 只接受配置里 token 一致的对端");
                }
                return delegate.handle(call);
            });
        }
        return guarded;
    }

    /** 契约实现（包内可见，用例可直接构造）。 */
    static final class AuthService implements AuthIdCardContract {

        private final IdCardValidator validator = HttpIdCardValidator.of(MainLogger.defaultLog,
                () -> ConfigCaches.common().getValueAsString(CommonConfigKeys.ID_CARD_VALIDATOR_URL.getKey()),
                () -> ConfigCaches.common().getValueAsString(CommonConfigKeys.ID_CARD_VALIDATOR_APP_CODE.getKey()),
                AddictionConst.ID_CARD_VALIDATOR_CACHE_SIZE);

        @Override
        public AuthIdCardReply authIdCard(AuthIdCardRequest request) {
            if (request == null || request.accountId() <= 0) {
                return new AuthIdCardReply(AuthIdCardOutcome.PARAM_ERROR, false);
            }
            String name = request.name();
            String idCard = request.idCard();
            if (name == null || name.isBlank() || name.length() > AddictionConst.MAX_REAL_NAME_LENGTH) {
                return new AuthIdCardReply(AuthIdCardOutcome.NAME_NOT_FORMAT, false);
            }
            if (!IdCardUtil.isIdCardRight(idCard)) {
                return new AuthIdCardReply(AuthIdCardOutcome.ID_CARD_NOT_FORMAT, false);
            }
            Optional<String> existing = Optional.ofNullable(
                    AccountDAO.selectIdCard(AccountDAO.router(), request.accountId()));
            if (existing.isPresent() && IdCardUtil.isIdCardRight(existing.get())) {
                // 幂等：已实名直接返回，不覆盖。
                return new AuthIdCardReply(AuthIdCardOutcome.ALREADY_AUTHENTICATED,
                        IdCardUtil.isAdult(new java.util.Date(), existing.get()));
            }
            ValidateResult validateResult;
            try {
                validateResult = ConfigCaches.common()
                        .getValueAsBoolean(CommonConfigKeys.USE_ID_CARD_VALIDATOR.getKey(), true)
                        ? validator.validate(name, idCard)
                        : ValidateResult.ID_CARD_CORRECT;
            } catch (RuntimeException e) {
                MainLogger.defaultLog.error("<PeerAuthIdCardOperation> 身份证校验服务调用失败。accountId={}",
                        request.accountId(), e);
                return new AuthIdCardReply(AuthIdCardOutcome.SERVER_ERROR, false);
            }
            if (validateResult != ValidateResult.ID_CARD_CORRECT) {
                return new AuthIdCardReply(toOutcome(validateResult), false);
            }
            AccountDAO.insertIdCard(AccountDAO.router(), request.accountId(), name, idCard);
            // 用户行在登录时由 UserData#updateIdCard 从账号表同步（userdata 按 userId 分片，
            // 这里没有「按 accountId 找用户」的合法查询路径，不做跨分片扫描）。
            MainLogger.defaultLog.info("<PeerAuthIdCardOperation> 实名通过：accountId={}", request.accountId());
            return new AuthIdCardReply(AuthIdCardOutcome.OK, IdCardUtil.isAdult(new java.util.Date(), idCard));
        }

        /** 核验结果 → 契约结果码。兜底一律失败，绝不落进成功路径。 */
        static AuthIdCardOutcome toOutcome(ValidateResult result) {
            if (result == null) {
                return AuthIdCardOutcome.SERVER_ERROR;
            }
            switch (result) {
                case NAME_OR_ID_CARD_ERROR:
                    return AuthIdCardOutcome.NAME_OR_ID_CARD_ERROR;
                case ID_CARD_NOT_EXISTS:
                    return AuthIdCardOutcome.ID_CARD_NOT_EXISTS;
                case PARAM_ERROR:
                    return AuthIdCardOutcome.PARAM_ERROR;
                case THIRD_SERVICE_POST_FAIL:
                case UN_DEFINE_THIRD_SERVICE_RESULT:
                    return AuthIdCardOutcome.THIRD_SERVICE_FAILED;
                case ID_CARD_VALIDATE_EXCEPTION:
                case VALIDATOR_INNER_ERROR:
                    return AuthIdCardOutcome.SERVER_ERROR;
                case ID_CARD_CORRECT:
                    throw new IllegalArgumentException("ID_CARD_CORRECT 不是失败结果，调用方必须先行判定");
                default:
                    return AuthIdCardOutcome.SERVER_ERROR;
            }
        }
    }
}
