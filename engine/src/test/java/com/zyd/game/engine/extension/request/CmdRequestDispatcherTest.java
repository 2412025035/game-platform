package com.zyd.game.engine.extension.request;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Field;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.engine.api.extension.request.CmdRequestListener;
import com.zyd.game.engine.api.extension.request.CmdRequestType;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.message.cmd.CmdRequest;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.protobuf.support.Message;

/**
 * P0-5：{@link CmdRequestDispatcher} 的两条修正。
 * <ol>
 *   <li><b>同一 cmd 被两个方法注册 → 启动期失败</b>。过去是 {@code put}（后者静默覆盖前者），
 *       现象是「某个 cmd 走的不是预期的方法」，而注解与配置看起来都对；</li>
 *   <li><b>监听器抛异常不逃出 {@code dispatch}</b>，且日志带 cmd / 会话 / 字节数上下文。
 *       逃出去会中断同一个会话邮箱里后续的消息处理。</li>
 * </ol>
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code putIfAbsent} 改回 {@code put}，
 * {@link #duplicateCmdFailsFastAtRegistration()} 失败（不再抛异常）。
 *
 * <p>并发约定：JUnit 默认单线程；注册与断言都在同一线程。
 */
public class CmdRequestDispatcherTest {

    @Test
    public void duplicateCmdFailsFastAtRegistration() {
        CmdRequestDispatcher dispatcher = new CmdRequestDispatcher(CmdRequestType.PROTOBUF);
        try {
            dispatcher.addListeners(new DuplicateCmdHolder());
            fail("同一 cmd 被两个方法注册时必须启动期失败（过去是后者静默覆盖前者）");
        } catch (IllegalStateException e) {
            String message = String.valueOf(e.getMessage());
            assertTrue("异常必须点名冲突的 cmd：" + message, message.contains("dup.cmd"));
            assertTrue("异常必须说明是重复注册：" + message, message.contains("重复注册"));
            assertTrue("异常必须给出冲突方法名：" + message,
                    message.contains("first") || message.contains("second"));
        }
    }

    @Test
    public void distinctCmdsAreBothRegistered() throws Exception {
        CmdRequestDispatcher dispatcher = new CmdRequestDispatcher(CmdRequestType.PROTOBUF);
        dispatcher.addListeners(new DistinctCmdHolder());

        Map<Object, CmdRequestListener> listeners = listenersOf(dispatcher);
        assertEquals("两个不同的 cmd 都必须注册成功", 2, listeners.size());
        assertNotNull(listeners.get("a.cmd"));
        assertNotNull(listeners.get("b.cmd"));
    }

    @Test
    public void listenerExceptionDoesNotEscapeDispatch() throws Exception {
        CmdRequestDispatcher dispatcher = new CmdRequestDispatcher(CmdRequestType.PROTOBUF);
        // 直接注入一个必抛异常的监听器：这里测的是 dispatch 的隔离性，
        // 而不是 Protobuf 反序列化（那条路径需要描述符池与映射表，属于另一层用例）。
        listenersOf(dispatcher).put("boom", new CmdRequestListener() {
            @Override
            public Object getCmd() {
                return "boom";
            }

            @Override
            public void notify(CmdRequest request, Session recipient) {
                throw new IllegalStateException("listener-boom");
            }
        });

        // 不抛异常即通过；若逃出去，同一个会话邮箱里后续消息会全部停摆。
        dispatcher.dispatch(new StubCmdRequest("boom"), null, 5);
    }

    @Test
    public void unknownCmdDoesNotThrow() {
        CmdRequestDispatcher dispatcher = new CmdRequestDispatcher(CmdRequestType.PROTOBUF);
        // 没有注册任何监听器：只应打一条 WARN，不能抛异常
        dispatcher.dispatch(new StubCmdRequest("missing"), null, 0);
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, CmdRequestListener> listenersOf(CmdRequestDispatcher dispatcher) throws Exception {
        Field field = CmdRequestDispatcher.class.getDeclaredField("cmd_CmdRequestListener");
        field.setAccessible(true);
        return (Map<Object, CmdRequestListener>) field.get(dispatcher);
    }

    /** 两个方法声明同一个 cmd。 */
    public static class DuplicateCmdHolder {
        @ListenCmdPbRequest("dup.cmd")
        public void first(String cmd, Message msg, Session session) {
        }

        @ListenCmdPbRequest("dup.cmd")
        public void second(String cmd, Message msg, Session session) {
        }
    }

    /** 两个方法各声明一个 cmd。 */
    public static class DistinctCmdHolder {
        @ListenCmdPbRequest("a.cmd")
        public void onA(String cmd, Message msg, Session session) {
        }

        @ListenCmdPbRequest("b.cmd")
        public void onB(String cmd, Message msg, Session session) {
        }
    }

    /** 最小请求桩：dispatch 只用到 getCmd()/getMessageType()。 */
    private static final class StubCmdRequest extends CmdRequest {
        private final String cmd;

        StubCmdRequest(String cmd) {
            this.cmd = cmd;
        }

        @Override
        public Object getCmd() {
            return cmd;
        }

        @Override
        public byte getMessageType() {
            return 0;
        }
    }
}
