package com.zyd.game.gameserver.user.account;

import java.util.Map;

import org.junit.Test;

import com.zyd.game.gameserver.user.idcard.ValidateResult;
import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.AuthIdCardOutcome;
import com.zyd.game.rpc.peer.PeerCallHandler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 实名操作的绑定层与结果映射。
 *
 * <p><b>不连库、不发 HTTP</b>：只测绑定名与纯函数映射。真正的写入路径需要分片库，
 * 由端到端验证覆盖。
 *
 * <p>结果映射是这里最要紧的部分：任何未覆盖的核验值都必须落到失败码，
 * 绝不能因为漏了一个分支而落进「写入实名」的成功路径。
 */
public class PeerAuthIdCardOperationTest {

    @Test
    public void operationBindsUnderDerivedName() {
        Map<String, PeerCallHandler> handlers = PeerAuthIdCardOperation.bind("");
        assertEquals(1, handlers.size());
        assertTrue(handlers.containsKey(AccountCalls.OPERATION_AUTH_ID_CARD));
        assertEquals(PeerAuthIdCardOperation.OPERATION, AccountCalls.OPERATION_AUTH_ID_CARD);
    }

    @Test
    public void tokenGuardWrapsButKeepsOperationNames() {
        Map<String, PeerCallHandler> guarded = PeerAuthIdCardOperation.bind("secret");
        assertEquals(1, guarded.size());
        assertTrue(guarded.containsKey(AccountCalls.OPERATION_AUTH_ID_CARD));
    }

    @Test
    public void everyFailureResultMapsToAFailureOutcome() {
        for (ValidateResult result : ValidateResult.values()) {
            if (result == ValidateResult.ID_CARD_CORRECT) {
                continue;
            }
            AuthIdCardOutcome outcome = PeerAuthIdCardOperation.AuthService.toOutcome(result);
            assertTrue(result + " 必须映射为失败结果，实际 " + outcome, outcome != AuthIdCardOutcome.OK);
        }
    }

    @Test
    public void nullResultIsServerError() {
        assertEquals(AuthIdCardOutcome.SERVER_ERROR, PeerAuthIdCardOperation.AuthService.toOutcome(null));
    }

    @Test
    public void specificMappings() {
        assertEquals(AuthIdCardOutcome.NAME_OR_ID_CARD_ERROR,
                PeerAuthIdCardOperation.AuthService.toOutcome(ValidateResult.NAME_OR_ID_CARD_ERROR));
        assertEquals(AuthIdCardOutcome.ID_CARD_NOT_EXISTS,
                PeerAuthIdCardOperation.AuthService.toOutcome(ValidateResult.ID_CARD_NOT_EXISTS));
        assertEquals(AuthIdCardOutcome.THIRD_SERVICE_FAILED,
                PeerAuthIdCardOperation.AuthService.toOutcome(ValidateResult.THIRD_SERVICE_POST_FAIL));
        assertEquals(AuthIdCardOutcome.SERVER_ERROR,
                PeerAuthIdCardOperation.AuthService.toOutcome(ValidateResult.VALIDATOR_INNER_ERROR));
    }
}
