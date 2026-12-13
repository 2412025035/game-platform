package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.PeerResult;

/**
 * {@link TokenGuard} 的三条口径：<b>空口令不校验、口令不对在业务之前拒绝、口令两侧空白不算数</b>。
 *
 * <h2>为什么只在这里测一次</h2>
 * 这段包装过去在七个入站操作里各有一份副本，每个操作的用例都要各测一遍口令。
 * 收敛成一处之后，口径由本用例守住；各操作的用例只需保留「它确实套了这层校验」的一条。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link TokenGuard#guard} 里的比对改成恒通过 →
 * {@link #wrongTokenIsRejectedBeforeTheDelegateRuns()} 红（业务会被执行）；
 * 把 {@code trim()} 去掉 → {@link #tokenIsComparedWithoutSurroundingWhitespace()} 红。
 */
public class TokenGuardTest {

    private static final String OPERATION = "test.guarded";

    @Test
    public void emptyTokenDisablesTheCheck() {
        Map<String, PeerCallHandler> handlers = Map.of(OPERATION, call -> PeerResult.of(new byte[] {1}));
        for (String noToken : new String[] {null, "", "   "}) {
            assertSame("空口令 = 不校验，不该再包一层", handlers, TokenGuard.guard(handlers, noToken));
        }
    }

    @Test
    public void wrongTokenIsRejectedBeforeTheDelegateRuns() throws Exception {
        AtomicInteger delegateCalls = new AtomicInteger();
        Map<String, PeerCallHandler> handlers = Map.of(OPERATION, call -> {
            delegateCalls.incrementAndGet();
            return PeerResult.of(new byte[0]);
        });
        Map<String, PeerCallHandler> guarded = TokenGuard.guard(handlers, "secret");

        for (Map<String, String> context : List.<Map<String, String>>of(Map.of(), Map.of("token", "wrong"))) {
            try {
                guarded.get(OPERATION).handle(new PeerCall(OPERATION, context, new byte[0]));
                fail("口令不对必须拒绝，不能执行业务");
            } catch (PeerCallRejectedException expected) {
                assertEquals(TokenGuard.REASON_BAD_TOKEN, expected.reason());
                assertTrue("拒绝信息要写清是哪个操作：" + expected.getMessage(),
                        expected.getMessage().contains(OPERATION));
            }
        }
        assertEquals("错口令连业务都不能碰", 0, delegateCalls.get());
    }

    @Test
    public void rightTokenReachesTheDelegate() throws Exception {
        AtomicInteger delegateCalls = new AtomicInteger();
        Map<String, PeerCallHandler> handlers = Map.of(OPERATION, call -> {
            delegateCalls.incrementAndGet();
            return PeerResult.of(new byte[] {7});
        });
        Map<String, PeerCallHandler> guarded = TokenGuard.guard(handlers, "secret");

        PeerResult result = guarded.get(OPERATION)
                .handle(new PeerCall(OPERATION, Map.of(TokenGuard.CONTEXT_KEY, "secret"), new byte[0]));

        assertEquals(1, delegateCalls.get());
        assertEquals(7, result.payload()[0]);
    }

    @Test
    public void tokenIsComparedWithoutSurroundingWhitespace() throws Exception {
        Map<String, PeerCallHandler> guarded = TokenGuard.guard(
                Map.of(OPERATION, call -> PeerResult.of(new byte[0])), "  secret  ");

        // 配置里的口令两侧多了空白时，对端按不带空白的值发过来也必须通过；
        // 否则与对端配置只差一个空格就会永远 BAD_TOKEN。
        guarded.get(OPERATION).handle(new PeerCall(OPERATION, Map.of(TokenGuard.CONTEXT_KEY, "secret"),
                new byte[0]));
    }

    @Test
    public void everyOperationIsWrappedAndOrderIsKept() {
        Map<String, PeerCallHandler> handlers = new LinkedHashMap<>();
        handlers.put("test.a", call -> PeerResult.of(new byte[0]));
        handlers.put("test.b", call -> PeerResult.of(new byte[0]));

        Map<String, PeerCallHandler> guarded = TokenGuard.guard(handlers, "secret");

        assertEquals(List.of("test.a", "test.b"), List.copyOf(guarded.keySet()));
        assertNotSame("每个操作都要套上校验，不能漏掉任何一个", handlers, guarded);
    }
}
