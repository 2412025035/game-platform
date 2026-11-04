package com.zyd.game.engine.handler;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import org.junit.Test;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.handler.MessageAsynHandler;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.handler.admin.AdminMessageHandler;
import com.zyd.game.engine.handler.pingpong.PingPongMessageHandler;
import com.zyd.game.engine.handler.cmd.CmdPbWithSeqMessageHandler;
import com.zyd.game.engine.handler.cmd.CmdPbWithoutSeqMessageHandler;

/**
 * 契约用例：请求处理路径必须经过 {@code SessionRequestLane} 串行化。
 * <p>
 * <b>为什么用"结构断言"而不是发一条真消息</b>：这里要守的不是某条业务逻辑，
 * 而是"以后加/改处理器时不要绕过串行化"这条<b>架构约束</b>。
 * 结构断言不依赖网络与协议细节，跑得快、失败信息直接指向违规的类。
 * <p>
 * 反面例子（这条用例存在的理由）：{@code AdminMessageHandler} 曾经自己起一个专用单线程
 * 执行命令，于是"管理命令改状态"与"同会话业务消息读状态"
 * 可以并发 —— 类型上看不出来，只有读到那段代码才知道。改成继承 {@code MessageAsynHandler}
 * 之后，{@code handleRequest} 是 {@code final} 的，结构上就绕不过去了。
 * <p>
 * 如果将来确实要让某个处理器不经过 lane（例如心跳），请同步修改本用例并写明理由 ——
 * 让"例外"变成一次显式的决定，而不是一次静默的偏离。
 */
public class LaneRoutedHandlerContractTest {

    @Test
    public void asyncBaseDeclaresFinalHandleRequest() throws Exception {
        Method handleRequest = MessageAsynHandler.class.getMethod(
                "handleRequest", MyByteBuffer.class, Session.class, int.class);

        assertTrue("MessageAsynHandler.handleRequest 必须是 final，否则子类可以静默绕过 lane",
                Modifier.isFinal(handleRequest.getModifiers()));
    }

    @Test
    public void businessAndAdminHandlersAreAsyncRouted() {
        assertRoutedThroughLane(AdminMessageHandler.class);
        assertRoutedThroughLane(CmdPbWithSeqMessageHandler.class);
        assertRoutedThroughLane(CmdPbWithoutSeqMessageHandler.class);
    }

    @Test
    public void routedHandlersDoNotOverrideHandleRequest() {
        assertDoesNotDeclareHandleRequest(AdminMessageHandler.class);
        assertDoesNotDeclareHandleRequest(CmdPbWithSeqMessageHandler.class);
        assertDoesNotDeclareHandleRequest(CmdPbWithoutSeqMessageHandler.class);
    }

    @Test
    public void pingPongStaysSynchronousOnPurpose() {
        // 心跳没有共享业务状态可竞争，投递只增加入队+调度开销、还会让 RTT 抖动。
        // 若哪天决定改成异步，请同步更新 PingPongMessageHandler 的类注释与本断言。
        assertFalse("PingPong 是刻意的同步例外，改为异步请先更新类注释与本用例",
                MessageAsynHandler.class.isAssignableFrom(PingPongMessageHandler.class));
    }

    private static void assertRoutedThroughLane(Class<?> handlerClass) {
        assertTrue(handlerClass.getSimpleName() + " 必须继承 MessageAsynHandler（经 SessionRequestLane 串行化）",
                MessageAsynHandler.class.isAssignableFrom(handlerClass));
    }

    private static void assertDoesNotDeclareHandleRequest(Class<?> handlerClass) {
        for (Method method : handlerClass.getDeclaredMethods()) {
            if ("handleRequest".equals(method.getName())) {
                throw new AssertionError(handlerClass.getSimpleName()
                        + " 自带 handleRequest，会绕过 lane 的串行化；请改为只实现 _handleRequest");
            }
        }
    }
}
