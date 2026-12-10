package com.zyd.game.gameserver.compat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import org.junit.Test;

import com.zyd.game.engine.api.session.SessionIdentifier;

/**
 * {@link SessionCloser} 的转发语义守卫（不需要外部依赖，默认构建里跑）。
 *
 * <h2>为什么这条必须测</h2>
 * 关闭会话这条链路最典型的失败是<b>静默</b>的：标识对不上时引擎「什么都不做」，
 * 既不改状态也不报错。所以这里断言传下去的是<b>哪个对象</b>，
 * 以及原因与延迟有没有原样带过去。
 *
 * <p>2026-11-17 删掉「旧引擎实现」那几条用例：旧引擎路径已退出，
 * 会话适配器随之删除，{@link SessionCloser} 只剩自有引擎一个实现。
 */
public class SessionCloserTest {

    @Test
    public void engineCloserPassesIdentifierReasonAndDelayThrough() {
        RecordingEngineAction action = new RecordingEngineAction();
        SessionCloser closer = new EngineSessionCloser(action);
        EngineOnlyIdentifier session = new EngineOnlyIdentifier();

        closer.closeSessionAsyn(session, "probe_kick", 200);

        assertSame("传下去的必须就是调用方给的那个标识（引擎按编号 + 注册时间匹配）",
                session, action.session);
        assertEquals("原因原样带过去（它会进 SessionCloseEvent 与日志）", "probe_kick", action.reason);
        assertEquals("延迟原样带过去", 200, action.delayMs);
    }

    private static final class RecordingEngineAction implements EngineSessionCloser.EngineCloseAction {
        private SessionIdentifier session;
        private String reason;
        private int delayMs;

        @Override
        public void close(SessionIdentifier session, String reason, int delayMs) {
            this.session = session;
            this.reason = reason;
            this.delayMs = delayMs;
        }
    }

    /** 一个最小的引擎口径标识。 */
    private static final class EngineOnlyIdentifier implements SessionIdentifier {

        @Override
        public Integer getSessionIdKey() {
            return 3;
        }

        @Override
        public long getRegisterTimeNS() {
            return 4L;
        }

        @Override
        public String getIP() {
            return null;
        }

        @Override
        public boolean identifierEquals(SessionIdentifier identifier) {
            return false;
        }
    }
}
