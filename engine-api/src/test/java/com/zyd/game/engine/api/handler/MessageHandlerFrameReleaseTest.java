package com.zyd.game.engine.api.handler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import org.junit.Test;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.SessionRequestExecutor;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageCreator;
import com.zyd.game.engine.api.session.Session;

import io.netty.buffer.Unpooled;

/**
 * P0-8 + P1-3：入站帧缓冲在每条路径上都<b>恰好释放一次</b>，且"提交被拒"是<b>可见</b>的。
 *
 * <h2>它守的是什么</h2>
 * {@code AbstractInboundHandler} 为每一条完整帧复制出一个 {@code MyByteBuffer} 交给处理器。
 * <ul>
 *   <li>正常处理：处理完 {@code refCnt == 0}，业务方法真的读到了数据；</li>
 *   <li>业务处理抛异常：仍然释放（{@code finally}），异常照常抛出；</li>
 *   <li>提交被拒（邮箱满）：<b>不往上传异常</b>（否则 {@code exceptionCaught} 会关掉一条合法连接），
 *       释放缓冲并回调 {@code onRequestRejected}；</li>
 *   <li>提交抛 {@code RejectedExecutionException}：按"被拒"同样处置（老执行器实现只抛不返回 false）。</li>
 * </ul>
 *
 * <p><b>为什么用 {@link Proxy} 造 Session / ServerContext</b>：本用例只想验证缓冲所有权与拒绝语义，
 * 不想拉起整个引擎（那会读配置、起事件总线）。
 *
 * <p><b>1:1 敏感性验证</b>：删掉 {@code MessageAsynHandler} 任务体里的 {@code finally}
 * 与拒绝分支里的释放，对应用例会以 {@code expected:<0> but was:<1>} 失败。
 */
public class MessageHandlerFrameReleaseTest {

    private static final MessageCreator<String, Object> READER = new MessageCreator<String, Object>() {
        @Override
        public String createReq(MyByteBuffer byteBuffer) {
            return new String(byteBuffer.getByteArray(byteBuffer.readableBytes()), StandardCharsets.UTF_8);
        }

        @Override
        public Object createResp() {
            return null;
        }
    };

    @Test
    public void asyncHandlerReleasesFrameAfterHandling() {
        List<String> handled = new ArrayList<String>();
        List<String> rejected = new ArrayList<String>();
        SessionRequestExecutor inline = new SessionRequestExecutor() {
            @Override
            public void submit(int sessionIdKey, Runnable task) {
                task.run();
            }
        };
        AsyncHandler handler = new AsyncHandler(context(inline), handled, rejected);

        MyByteBuffer input = frame("hello-async");
        handler.handleRequest(input, session(), 11);

        assertEquals("业务方法必须真的拿到数据", 1, handled.size());
        assertEquals("hello-async", handled.get(0));
        assertEquals(0, rejected.size());
        assertEquals("处理结束后帧缓冲必须被释放", 0, input.buf().refCnt());
    }

    @Test
    public void syncHandlerReleasesFrameAfterHandling() {
        List<String> handled = new ArrayList<String>();
        SyncHandler handler = new SyncHandler(context(noopExecutor()), handled);

        MyByteBuffer input = frame("hello-sync");
        handler.handleRequest(input, session(), 10);

        assertEquals("hello-sync", handled.get(0));
        assertEquals(0, input.buf().refCnt());
    }

    @Test
    public void syncHandlerReleasesFrameWhenHandlingThrows() {
        SyncHandler handler = new SyncHandler(context(noopExecutor()), new ArrayList<String>()) {
            @Override
            public void _handleRequest(String request, Session recipient, int inByteNum) {
                throw new IllegalStateException("business-boom");
            }
        };

        MyByteBuffer input = frame("boom");
        try {
            handler.handleRequest(input, session(), 4);
            fail("业务处理抛异常时必须原样抛出（同步路径不吞业务异常）");
        } catch (IllegalStateException expected) {
            assertEquals("business-boom", expected.getMessage());
        }
        assertEquals("即使处理抛异常，帧缓冲也必须释放", 0, input.buf().refCnt());
    }

    @Test
    public void asyncRejectionReleasesFrameAndCallsHook() {
        List<String> handled = new ArrayList<String>();
        List<String> rejected = new ArrayList<String>();
        SessionRequestExecutor rejecting = new SessionRequestExecutor() {
            @Override
            public void submit(int sessionIdKey, Runnable task) {
                throw new AssertionError("P1-3 之后调用方应走 trySubmit");
            }

            @Override
            public boolean trySubmit(int sessionIdKey, Runnable task) {
                return false;
            }
        };
        AsyncHandler handler = new AsyncHandler(context(rejecting), handled, rejected);

        MyByteBuffer input = frame("rejected");
        handler.handleRequest(input, session(), 8);

        assertEquals("任务没入队时，必须由提交方释放帧缓冲", 0, input.buf().refCnt());
        assertEquals("任务没入队，业务方法不该被调用", 0, handled.size());
        assertEquals("拒绝必须可见（回调 onRequestRejected）", 1, rejected.size());
    }

    @Test
    public void asyncSubmitExceptionIsTreatedAsRejection() {
        List<String> handled = new ArrayList<String>();
        List<String> rejected = new ArrayList<String>();
        SessionRequestExecutor throwing = new SessionRequestExecutor() {
            @Override
            public void submit(int sessionIdKey, Runnable task) {
                throw new RejectedExecutionException("mailbox-full");
            }
        };
        AsyncHandler handler = new AsyncHandler(context(throwing), handled, rejected);

        MyByteBuffer input = frame("throwing");
        // 不抛异常：邮箱满不是协议错误，往上传会关掉一条合法连接。
        handler.handleRequest(input, session(), 8);

        assertEquals(0, input.buf().refCnt());
        assertEquals(0, handled.size());
        assertEquals("执行器直接抛异常时，同样要回调拒绝钩子", 1, rejected.size());
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static MyByteBuffer frame(String payload) {
        return new MyByteBuffer(Unpooled.copiedBuffer(payload, StandardCharsets.UTF_8));
    }

    private static SessionRequestExecutor noopExecutor() {
        return new SessionRequestExecutor() {
            @Override
            public void submit(int sessionIdKey, Runnable task) {
                throw new AssertionError("同步处理器不该使用会话串行执行器");
            }
        };
    }

    private static Session session() {
        return (Session) Proxy.newProxyInstance(MessageHandlerFrameReleaseTest.class.getClassLoader(),
                new Class<?>[]{Session.class}, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getSessionIdKey".equals(name)) {
                        return 1;
                    }
                    Class<?> returnType = method.getReturnType();
                    if (returnType == boolean.class) {
                        return Boolean.FALSE;
                    }
                    if (returnType == int.class) {
                        return 0;
                    }
                    if (returnType == long.class) {
                        return 0L;
                    }
                    return null;
                });
    }

    private static ServerContext context(SessionRequestExecutor executor) {
        return (ServerContext) Proxy.newProxyInstance(MessageHandlerFrameReleaseTest.class.getClassLoader(),
                new Class<?>[]{ServerContext.class}, (proxy, method, args) -> {
                    if ("sessionRequestExecutor".equals(method.getName())) {
                        return executor;
                    }
                    Class<?> returnType = method.getReturnType();
                    if (returnType == boolean.class) {
                        return Boolean.FALSE;
                    }
                    return null;
                });
    }

    /** 异步处理器：把反序列化结果交给业务方法，并记录拒绝回调。 */
    private static final class AsyncHandler extends MessageAsynHandler<String, Object> {
        private final List<String> handled;
        private final List<String> rejected;

        AsyncHandler(ServerContext server, List<String> handled, List<String> rejected) {
            super((byte) 1, false, server);
            this.handled = handled;
            this.rejected = rejected;
        }

        @Override
        protected MessageCreator<String, Object> newRequestMessageConverter(byte type, boolean isProtobufInput,
                ServerContext server) {
            return READER;
        }

        @Override
        public void _handleRequest(String request, Session recipient, int inByteNum) {
            handled.add(request);
        }

        @Override
        protected void onRequestRejected(Session recipient, int inByteNum, Throwable cause) {
            rejected.add(inByteNum + ":" + (cause == null ? "rejected" : cause.getClass().getSimpleName()));
        }
    }

    /** 同步处理器。 */
    private static class SyncHandler extends MessageHandlerBase<String, Object> {
        private final List<String> handled;

        SyncHandler(ServerContext server, List<String> handled) {
            super((byte) 2, false, server);
            this.handled = handled;
        }

        @Override
        protected MessageCreator<String, Object> newRequestMessageConverter(byte type, boolean isProtobufInput,
                ServerContext server) {
            return READER;
        }

        @Override
        public void _handleRequest(String request, Session recipient, int inByteNum) {
            handled.add(request);
        }
    }
}
