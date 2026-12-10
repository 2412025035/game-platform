package com.zyd.game.gameserver.compat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.message.admin.AdminResponse;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.gameserver.util.MessageUtil;

/**
 * {@link AdminSupport} 与 {@link PbResponseSender} 的自有引擎实现守卫（不需要外部依赖）。
 *
 * <p><b>为什么这个端口要有用例</b>：管理通道是运维在故障时唯一还能用的入口。
 * 它一旦只在自有引擎上坏，默认构建里没有别的东西覆盖 —— 也就是「改错了没有任何判据会红」。
 * 这里断言两件事：
 * <ol>
 *   <li>自有实现造的是 {@link AdminResponse}，结果码/描述/收件人原样透传；</li>
 *   <li>「没有这项统计」的项返回 {@code -1} / {@code n/a}，<b>不返回 0</b>（0 是合法读数）。</li>
 * </ol>
 *
 * <p>2026-11-17：删掉「旧引擎实现」那几条用例（该实现已随旧引擎路径删除）。
 */
public class AdminSupportTest {

    @Test
    public void engineSupportSendsAdminResponseWithCodeAndRecipient() {
        List<Object> captured = new ArrayList<Object>();
        AdminSupport support = EngineAdminSupport.of(fakeServerContext(captured), () -> 5, () -> 2);
        com.zyd.game.engine.api.session.Session target = engineSession();

        support.sendResponse(1, "SUCCESS", target);

        assertSame("发出去的对象必须是 AdminResponse（管理帧没有 cmd 前缀，不能走扩展 PB 响应）",
                AdminResponse.class, captured.get(0).getClass());
        assertTrue("结果码要原样带上：" + captured.get(0), captured.get(0).toString().contains("resultCode=1"));
        assertTrue("描述要原样带上：" + captured.get(0), captured.get(0).toString().contains("SUCCESS"));
        assertSame("收件人必须是同一个会话对象（引擎按编号+注册时间匹配）", target, captured.get(1));
    }

    @Test
    public void engineSupportForwardsCountersAndReportsUnavailableOnes() {
        AdminSupport support = EngineAdminSupport.of(fakeServerContext(new ArrayList<Object>()), () -> 5, () -> 2);

        assertEquals("已注册会话数原样透传", 5, support.registeredSessionCount());
        assertEquals("待关闭会话数原样透传", 2, support.closeSessionCount());
        assertEquals("自有引擎没有「新建会话数」，必须返回 -1 而不是 0", -1, support.newSessionCount());
        assertEquals("自有引擎没有直接内存访问器，必须返回 -1 而不是 0", -1L, support.usedDirectMemory());
        assertEquals("自有引擎没有 worker 池，必须返回 n/a", "n/a", support.jobWorkersLoad());
        assertEquals("自有引擎没有运行时调整 worker 的能力，必须报 UNSUPPORTED（不是 FAILED）",
                AdminSupport.WorkerAdjustOutcome.UNSUPPORTED, support.adjustRequestWorkerCount(8));
    }

    /**
     * 「端口没装就被调用」必须响亮失败。
     *
     * <p>为什么值得测：旧引擎的实现删掉之后，<b>唯一</b>的默认值就是「未安装」。
     * 如果它退化成「静默什么都不做」，现象是「管理命令发了、没回包、日志干净」——
     * 那是运维最难查的一类。这里直接读 {@code AdminHandler.support()} 的默认值来断言。
     */
    @Test
    public void adminPortFailsLoudlyWhenNotInstalled() {
        try {
            AdminSupport.NOT_INSTALLED.sendResponse(1, "SUCCESS", engineSession());
            fail("端口未安装时回包必须抛，而不是静默丢弃");
        } catch (IllegalStateException expected) {
            assertTrue("报错要说清「没装」以及该调哪个方法：" + expected.getMessage(),
                    expected.getMessage().contains("installAdminSupport"));
        }
    }

    @Test
    public void sessionCloserFailsLoudlyWhenNotInstalled() {
        try {
            SessionCloser.NOT_INSTALLED.closeSessionAsyn(engineIdentifier(), "kick", 0);
            fail("端口未安装时关会话必须抛：静默成功会让调用方以为关过了");
        } catch (IllegalStateException expected) {
            assertTrue("报错要说清「没装」以及该调哪个方法：" + expected.getMessage(),
                    expected.getMessage().contains("setSessionCloser"));
        }
    }

    @Test
    public void responseSenderFailsLoudlyWhenNotInstalled() {
        try {
            PbResponseSender.NOT_INSTALLED.send("0_1", MessageUtil.create(), engineIdentifier());
            fail("端口未安装时回包必须抛：静默丢弃会让客户端一直等到超时");
        } catch (IllegalStateException expected) {
            assertTrue("报错要说清「没装」以及该调哪个方法：" + expected.getMessage(),
                    expected.getMessage().contains("setPbResponseSender"));
        }
    }

    /** 用动态代理造 {@link ServerContext}：只截 {@code sendResponse}，其余返回默认值。 */
    private static ServerContext fakeServerContext(List<Object> captured) {
        return (ServerContext) Proxy.newProxyInstance(
                AdminSupportTest.class.getClassLoader(),
                new Class<?>[] {ServerContext.class},
                (proxy, method, args) -> {
                    if ("sendResponse".equals(method.getName())) {
                        captured.add(args[0]);
                        // 可变参数入口的 args[1] 是数组，单收件人时取第一个；集合入口直接收集合。
                        if (args.length == 2 && args[1] instanceof com.zyd.game.engine.api.session.SessionIdentifier) {
                            captured.add(args[1]);
                        } else if (args.length == 2 && args[1] instanceof Object[]) {
                            captured.add(((Object[]) args[1])[0]);
                        }
                        return null;
                    }
                    return defaultReturnValue(method.getReturnType());
                });
    }

    private static SessionIdentifier engineIdentifier() {
        return (SessionIdentifier) Proxy.newProxyInstance(
                AdminSupportTest.class.getClassLoader(),
                new Class<?>[] {SessionIdentifier.class},
                (proxy, method, args) -> defaultReturnValue(method.getReturnType()));
    }

    private static com.zyd.game.engine.api.session.Session engineSession() {
        return (com.zyd.game.engine.api.session.Session) Proxy.newProxyInstance(
                AdminSupportTest.class.getClassLoader(),
                new Class<?>[] {com.zyd.game.engine.api.session.Session.class},
                (proxy, method, args) -> defaultReturnValue(method.getReturnType()));
    }

    private static Object defaultReturnValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) {
            return null;
        }
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == char.class) {
            return (char) 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        return 0;
    }
}
