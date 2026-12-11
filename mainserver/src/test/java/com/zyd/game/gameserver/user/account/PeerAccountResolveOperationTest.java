package com.zyd.game.gameserver.user.account;

import java.util.Map;

import org.junit.Test;

import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.peer.PeerCallHandler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@code account.resolveOrCreate} 的<b>绑定层</b>守卫：操作名与契约推导一致、codec 齐全、口令守卫不改名。
 *
 * <p>不连库：{@code bind} 只做反射校验与包装。真正的建号路径需要真实分片库，由端到端验证覆盖。
 */
public class PeerAccountResolveOperationTest {

    @Test
    public void operationBindsUnderDerivedName() {
        Map<String, PeerCallHandler> handlers = PeerAccountResolveOperation.bind("");
        assertEquals(1, handlers.size());
        assertTrue(handlers.containsKey(AccountCalls.OPERATION_ACCOUNT));
        assertEquals(PeerAccountResolveOperation.OPERATION, AccountCalls.OPERATION_ACCOUNT);
    }

    @Test
    public void tokenGuardWrapsButKeepsOperationNames() {
        Map<String, PeerCallHandler> guarded = PeerAccountResolveOperation.bind("secret");
        assertEquals(1, guarded.size());
        assertTrue(guarded.containsKey(AccountCalls.OPERATION_ACCOUNT));
    }
}
