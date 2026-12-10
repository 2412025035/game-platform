package com.zyd.game.gameserver.compat;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.message.admin.AdminResponse;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.gameserver.util.MessageUtil;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * {@link PbResponseSender} / {@link AdminSupport} 的自有引擎实现转发语义守卫（不需要外部依赖）。
 *
 * <h2>为什么这个端口要有用例</h2>
 * 它承载两条<b>都在登录主路径上</b>的回包 —— 登录结果（{@code 0_0}/{@code 0_1}）与顶号/防沉迷通知
 * （{@code 0_A}/{@code 0_B}）。这两条如果只在自有引擎上错，端到端探针未必能看出来，
 * 默认构建里的其它用例也不覆盖 —— 也就是「改错了没有任何判据会红」。所以这里直接断言：
 * <ol>
 *   <li>自有实现造的是 {@link AdminResponse}（<b>不是</b>扩展 PB 响应），结果码/描述/收件人原样透传；</li>
 *   <li>「没有这项统计」的项返回 {@code -1} / {@code n/a}，<b>不返回 0</b>（0 是合法读数）。</li>
 * </ol>
 *
 * <p>2026-11-17：删掉「旧引擎实现」那几条用例（该实现已随旧引擎路径删除）。
 */
public class PbResponseSenderTest {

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
     * 回包端口必须把「cmd / 消息 / 收件人」原样交给引擎，且不修改消息体。
     *
     * <p>为什么值得单独断言：这条链上任何一步「顺手补个默认值」都会让客户端收到的字段与
     * 服务端以为发出去的不一致，而两边都不会报错。
     */
    @Test
    public void engineSenderPassesCmdMessageAndRecipientThrough() {
        List<Object> captured = new ArrayList<Object>();
        PbResponseSender sender = EnginePbResponseSender.of(fakeServerContext(captured));
        SessionIdentifier target = engineIdentifier();
        com.zyd.game.protobuf.support.Message message = MessageUtil.create();
        message.putInt("resultConst", 1);

        sender.send("0_1", message, target);

        assertEquals("cmd 必须原样带过去", "0_1", captured.get(0));
        assertSame("收件人必须是同一个标识对象", target, captured.get(2));
        assertTrue("消息里的字段必须按同名搬过去（resultConst=1）：" + captured.get(1),
                captured.get(1).toString().contains("resultConst"));
    }

    /** 用动态代理造 {@link ServerContext}：截 {@code sendResponse} 与 {@code sendCmdPbResponse}，其余返回默认值。 */
    private static ServerContext fakeServerContext(List<Object> captured) {
        return (ServerContext) Proxy.newProxyInstance(
                PbResponseSenderTest.class.getClassLoader(),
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
                    if ("sendCmdPbResponse".equals(method.getName())) {
                        captured.add(args[0]);
                        captured.add(args[1]);
                        java.util.Collection<?> recipients = (java.util.Collection<?>) args[2];
                        captured.add(recipients.iterator().next());
                        return null;
                    }
                    return defaultReturnValue(method.getReturnType());
                });
    }

    private static com.zyd.game.engine.api.session.Session engineSession() {
        return (com.zyd.game.engine.api.session.Session) Proxy.newProxyInstance(
                PbResponseSenderTest.class.getClassLoader(),
                new Class<?>[] {com.zyd.game.engine.api.session.Session.class},
                (proxy, method, args) -> defaultReturnValue(method.getReturnType()));
    }

    private static SessionIdentifier engineIdentifier() {
        return (SessionIdentifier) Proxy.newProxyInstance(
                PbResponseSenderTest.class.getClassLoader(),
                new Class<?>[] {SessionIdentifier.class},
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
