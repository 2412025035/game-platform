package com.zyd.game.gameserver.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.compat.AdminSupport;

/**
 * 管理命令分发的守卫：<b>找到处理器就调它、找不到就回 UNSUPPORTED、处理器抛异常就回 EXCEPTION</b>。
 *
 * <p><b>为什么三条都要测</b>：这三条是「GM 工具会不会一直转圈」的全部判据。两条失败路径
 * （未知命令、处理器抛异常）最容易被漏 —— 它们的现象是「命令敲下去没有任何反应」，
 * 而服务端可能只打了一条日志，运维会先怀疑网络。
 *
 * <p><b>为什么要装一个录制用的 {@link AdminSupport}</b>：两条失败路径都走
 * {@code AdminHandler.support().sendResponse(...)}，而默认实现是外部门面
 * （{@code ServerEngine.instance}，用例里 {@code inner} 为 null 会 NPE）。
 * 装一次录制实现后，用例就能断言「回了哪个码」。
 *
 * <p><b>全局状态</b>：{@code AdminHandler.support()} 是进程级静态字段，安装<b>只允许一次</b>
 * （再装抛 {@code IllegalStateException}）。所以这里用 {@code @BeforeClass} 装一次，
 * 并在类注释里写明：<b>本类是仓库里唯一安装它的地方</b>。将来若另一个用例也要装，
 * 第二个会以一条明确的 {@code IllegalStateException} 失败 —— 那正是我们想要的行为
 * （而不是让两个用例互相覆盖、跑出与顺序相关的假绿）。
 *
 * <p><b>命令表怎么隔离</b>：{@link AdminCommandDispatcher#HANDLERS} 是静态表，
 * 本类在 {@code @Before} 存一份快照、换成只有测试命令的表，{@code @After} 还原 ——
 * 这样既不动真实命令，也不会让其它用例看到测试命令。
 */
public class AdminDispatchTest {

    private static final List<Object[]> RESPONSES = new ArrayList<>();

    /**
     * 录制用 {@link AdminSupport} 的「调整 worker 数」结果，用例可改。
     *
     * <p>为什么做成可变静态字段：{@code installAdminSupport} 只允许装一次（进程级），
     * 所以三个用例只能共用同一个实现，靠改这个字段切换分支。
     */
    private static volatile AdminSupport.WorkerAdjustOutcome workerAdjustOutcome =
            AdminSupport.WorkerAdjustOutcome.SUCCESS;

    private Map<String, AdminHandler> savedHandlers;

    @BeforeClass
    public static void installRecordingSupport() {
        AdminHandler.installAdminSupport(new AdminSupport() {
            @Override
            public void sendResponse(int resultCode, String description, Session target) {
                RESPONSES.add(new Object[] {resultCode, description, target});
            }

            @Override
            public int newSessionCount() {
                return -1;
            }

            @Override
            public int registeredSessionCount() {
                return -1;
            }

            @Override
            public int closeSessionCount() {
                return -1;
            }

            @Override
            public long usedDirectMemory() {
                return -1;
            }

            @Override
            public long maxDirectMemory() {
                return -1;
            }

            @Override
            public String jobWorkersLoad() {
                return "n/a";
            }

            @Override
            public WorkerAdjustOutcome adjustRequestWorkerCount(int size) {
                return workerAdjustOutcome;
            }
        });
    }

    @Before
    public void replaceHandlerTable() {
        savedHandlers = new LinkedHashMap<>(AdminCommandDispatcher.HANDLERS);
        AdminCommandDispatcher.HANDLERS.clear();
        RESPONSES.clear();
    }

    @After
    public void restoreHandlerTable() {
        AdminCommandDispatcher.HANDLERS.clear();
        AdminCommandDispatcher.HANDLERS.putAll(savedHandlers);
        RESPONSES.clear();
    }

    @Test
    public void dispatchInvokesMatchingHandlerWithSameEvent() {
        RecordingHandler handler = new RecordingHandler("probe");
        AdminCommandDispatcher.HANDLERS.put("probe_ok", handler);
        AdminRequestEvent event = newEvent("probe_ok", new String[] {"a", "b"});

        AdminCommandDispatcher.dispatch(event);

        assertEquals("命令必须被处理一次", 1, handler.calls);
        assertSame("事件要原样交给处理器（cmd/args/user 不能在中间被复制或改写）", event, handler.lastEvent);
        assertTrue("处理器自己回包，不该再走失败路径：" + RESPONSES, RESPONSES.isEmpty());
    }

    @Test
    public void unknownCommandRepliesUnsupported() {
        AdminRequestEvent event = newEvent("no_such_cmd", new String[0]);

        AdminCommandDispatcher.dispatch(event);

        assertEquals("未知命令必须回一条应答（不回等于 GM 工具一直转圈）", 1, RESPONSES.size());
        assertEquals("结果码必须是 UNSUPPORTED", AdminResultCode.UNSUPPORTED, RESPONSES.get(0)[0]);
        assertSame("应答要发回发起命令的那条会话", event.session, RESPONSES.get(0)[2]);
    }

    @Test
    public void handlerExceptionRepliesExceptionInsteadOfPropagating() {
        AdminCommandDispatcher.HANDLERS.put("probe_boom", new AdminHandler("boom") {
            @Override
            public void handleEvent(AdminRequestEvent event) {
                throw new IllegalStateException("故意抛");
            }
        });
        AdminRequestEvent event = newEvent("probe_boom", new String[0]);

        AdminCommandDispatcher.dispatch(event);

        assertEquals("处理器抛异常时必须回一条 EXCEPTION 应答", 1, RESPONSES.size());
        assertEquals(AdminResultCode.EXCEPTION, RESPONSES.get(0)[0]);
    }

    // ---------------------------------------------------------------- adjust_request_worker_size

    /**
     * 三种结果各回什么。
     *
     * <p><b>为什么放在本类</b>：{@code AdminHandler.installAdminSupport} 是<b>进程级、只允许一次</b>，
     * 而本类已经装了录制实现。另起一个类再装会以 {@code IllegalStateException} 失败 ——
     * 那正是那条守卫的设计意图（而不是让两个类互相覆盖、跑出与顺序相关的假绿）。
     *
     * <p><b>为什么「不支持」与「被拒绝」必须分开</b>：运维看到「调整失败」会去查 worker 池，
     * 而自有引擎根本没有运行时调整接口 —— 说明里必须写明这一点，否则他会反复重试。
     */
    @Test
    public void adjustWorkerSizeSuccessRepliesSuccess() {
        workerAdjustOutcome = AdminSupport.WorkerAdjustOutcome.SUCCESS;
        registerAdjustHandler();

        AdminCommandDispatcher.dispatch(newEvent("adjust_request_worker_size", new String[] {"8"}));

        assertEquals(AdminResultCode.SUCCESS, RESPONSES.get(0)[0]);
        assertTrue("成功时说明里要带目标值：" + RESPONSES.get(0)[1],
                String.valueOf(RESPONSES.get(0)[1]).contains("8"));
    }

    @Test
    public void adjustWorkerSizeFailedRepliesExecuteFail() {
        workerAdjustOutcome = AdminSupport.WorkerAdjustOutcome.FAILED;
        registerAdjustHandler();

        AdminCommandDispatcher.dispatch(newEvent("adjust_request_worker_size", new String[] {"8"}));

        assertEquals("引擎拒绝时必须回 EXECUTE_FAIL", AdminResultCode.EXECUTE_FAIL, RESPONSES.get(0)[0]);
        assertTrue("要说明是「被请求执行器拒绝」，不能与「能力不存在」混为一谈：" + RESPONSES.get(0)[1],
                String.valueOf(RESPONSES.get(0)[1]).contains("rejected"));
    }

    @Test
    public void adjustWorkerSizeUnsupportedSaysSoExplicitly() {
        workerAdjustOutcome = AdminSupport.WorkerAdjustOutcome.UNSUPPORTED;
        registerAdjustHandler();

        AdminCommandDispatcher.dispatch(newEvent("adjust_request_worker_size", new String[] {"8"}));

        assertEquals("能力不存在时也要回包（不回等于 GM 工具干等）",
                AdminResultCode.EXECUTE_FAIL, RESPONSES.get(0)[0]);
        String description = String.valueOf(RESPONSES.get(0)[1]);
        assertTrue("必须写明「不支持」：" + description, description.contains("不支持"));
        assertTrue("必须给出替代做法（改配置 + 重启），否则运维只会反复重试：" + description,
                description.contains("启动期配置"));
    }

    @Test
    public void adjustWorkerSizeRejectsNonNumericArgument() {
        registerAdjustHandler();

        AdminCommandDispatcher.dispatch(newEvent("adjust_request_worker_size", new String[] {"abc"}));

        assertEquals("参数不是数字要回 WRONG_ARGUMENTS（不能当成引擎拒绝）",
                AdminResultCode.WRONG_ARGUMENTS, RESPONSES.get(0)[0]);
    }

    @Test
    public void adjustWorkerSizeRejectsMissingArgument() {
        registerAdjustHandler();

        AdminCommandDispatcher.dispatch(newEvent("adjust_request_worker_size", new String[0]));

        assertEquals(AdminResultCode.WRONG_ARGUMENTS, RESPONSES.get(0)[0]);
    }

    /** 把真实的 adjust 处理器放进测试表（表在 {@code @Before} 里被清空过）。 */
    private static void registerAdjustHandler() {
        AdminCommandDispatcher.HANDLERS.put("adjust_request_worker_size",
                new AdminHandler_AdjustRequestWorkerSize("test"));
    }

    /** 会话只当「发应答的目标」，用代理即可（不碰引擎与网络）。 */
    private static AdminRequestEvent newEvent(String cmd, String[] cmdArgs) {
        Session session = (Session) Proxy.newProxyInstance(
                AdminDispatchTest.class.getClassLoader(),
                new Class<?>[] {Session.class},
                (proxy, method, args) -> null);
        return new AdminRequestEvent(session, "probe_admin", cmd, cmdArgs);
    }

    /** 只记「被调了几次、拿到哪个事件」，回包由父类的端口走。 */
    private static final class RecordingHandler extends AdminHandler {

        int calls;

        AdminRequestEvent lastEvent;

        RecordingHandler(String description) {
            super(description);
        }

        @Override
        public void handleEvent(AdminRequestEvent event) {
            calls++;
            lastEvent = event;
        }
    }
}
