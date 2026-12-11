package com.zyd.game.gameserver.user.login;

import java.util.Map;

import org.junit.Test;

import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.peer.PeerCallHandler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@code user.resolveOrCreate} 的<b>绑定层</b>守卫：操作名与契约推导一致、codec 齐全、口令守卫不改名。
 *
 * <p>不连库、不起区服：{@code bind} 只做反射校验与包装。建号路径需要真实分片库，由端到端验证覆盖。
 */
public class PeerUserResolveOperationTest {

    @Test
    public void operationBindsUnderDerivedName() {
        Map<String, PeerCallHandler> handlers = PeerUserResolveOperation.bind("");
        assertEquals(1, handlers.size());
        assertTrue(handlers.containsKey(AccountCalls.OPERATION_USER));
        assertEquals(PeerUserResolveOperation.OPERATION, AccountCalls.OPERATION_USER);
    }

    @Test
    public void tokenGuardWrapsButKeepsOperationNames() {
        Map<String, PeerCallHandler> guarded = PeerUserResolveOperation.bind("secret");
        assertEquals(1, guarded.size());
        assertTrue(guarded.containsKey(AccountCalls.OPERATION_USER));
    }
}
