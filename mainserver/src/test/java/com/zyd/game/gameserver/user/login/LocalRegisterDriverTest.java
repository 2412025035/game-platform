package com.zyd.game.gameserver.user.login;

import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.user.UserConstTextIdHelper;
import com.zyd.game.gameserver.user.UserResultConst;
import org.junit.Test;

import java.lang.reflect.Proxy;

import static org.junit.Assert.*;

/**
 * {@link LocalRegisterDriver} 的编排守卫（不需要外部依赖，默认构建里跑）。
 *
 * <h2>为什么这条必须测</h2>
 * 这个类的职责只有一个：<b>保证「校验失败 / 校验抛异常」一定会走到失败回调</b>。
 * 失败回调（{@code onRejected}）负责回包 + 关会话；漏掉它的话，
 * 客户端会一直等到超时，而服务端<b>没有任何错误日志</b> —— 这是登录链最容易漏、也最难查的一条。
 *
 * <p>成功路径（{@code register}）需要数据库与区服，不在本用例覆盖；它由
 * {@code OwnEngineLoginProbe --flow=business} 覆盖（外部引擎的 {@code XtLifecycleProbe}
 * 已随 userjob 路径删除）。
 * 这里只锁「不该进业务的时候绝不进」。
 *
 * <h2>2026-11-02：驱动只依赖自有契约</h2>
 * 本用例的替身实现的是 {@link LoginRegisterPlan}（自有），<b>不 import userjob 的任何类型</b> ——
 * 也就是说「自有引擎的登录链不依赖 userjob」这条结论，在这里是可编译的判据，而不是文档里的一句话。
 * 原先那条「传进来的 manager 不是 {@code AbstractLoginRegistrar} 就抛异常」的用例
 * 已删除：那种情况现在<b>编译不过</b>（类型系统取代了运行期检查），留着只会测一个不存在的分支。
 */
public class LocalRegisterDriverTest {

    @Test
    public void validateFailureInvokesOnRejectedWithSameResult() {
        RecordingPlan plan = new RecordingPlan();
        plan.validation = LoginRegisterPlan.Validation.failed(UserResultConst.PARAM_ERROR, 12345);
        LoginSessionHandle sessionHandle = newHandle();

        LocalRegisterDriver.registerLocally(sessionHandle, plan);

        assertSame("失败回调必须收到同一个 sessionHandle", sessionHandle, plan.rejectedHandle);
        assertSame("失败码必须原样传下去", UserResultConst.PARAM_ERROR, plan.rejectedResultConst);
        assertEquals("失败文案 id 必须原样传下去", 12345, plan.rejectedTextUId);
        assertTrue("校验失败时绝不能进注册主体（会白建 User、白发回包）", !plan.registerCalled);
    }

    @Test
    public void validateExceptionFailsLoudlyInsteadOfSilentlyReturning() {
        RecordingPlan plan = new RecordingPlan();
        plan.validateThrows = new IllegalStateException("校验炸了");
        LoginSessionHandle sessionHandle = newHandle();

        LocalRegisterDriver.registerLocally(sessionHandle, plan);

        assertSame(sessionHandle, plan.rejectedHandle);
        assertSame("校验抛异常时按「区服关闭」类失败处理（与 doRegister 的兜底一致）",
                UserResultConst.ZONE_IS_CLOSING, plan.rejectedResultConst);
        assertEquals(UserConstTextIdHelper.LOGIN_PROMPT_EXCEPTION, plan.rejectedTextUId);
        assertTrue(!plan.registerCalled);
    }

    @Test
    public void validateSuccessGoesToRegisterWithEmptyPreMachineLocation() {
        RecordingPlan plan = new RecordingPlan();
        plan.validation = LoginRegisterPlan.Validation.OK;
        LoginSessionHandle sessionHandle = newHandle();

        LocalRegisterDriver.registerLocally(sessionHandle, plan);

        assertTrue("校验通过必须进注册主体", plan.registerCalled);
        assertSame("注册主体必须收到同一个 sessionHandle", sessionHandle, plan.registeredHandle);
        assertEquals("本地驱动的机器位置必须传空串（更保守：倾向销毁而不是复用离线对象）",
                "", plan.registeredPreMachineLocation);
        assertNull("校验通过时不该走失败回调", plan.rejectedHandle);
    }

    @Test
    public void nullValidationIsTreatedAsSuccessLikeTheLegacyPath() {
        RecordingPlan plan = new RecordingPlan();
        plan.validation = null;
        LoginSessionHandle sessionHandle = newHandle();

        LocalRegisterDriver.registerLocally(sessionHandle, plan);

        assertTrue("返回 null 按「通过」处理：外部路径的语义是「没返回失败结果就是通过」，"
                + "不能只在 lane 上多造一条失败规则", plan.registerCalled);
    }

    @Test
    public void failedValidationWithoutResultConstIsRejectedAtConstruction() {
        try {
            LoginRegisterPlan.Validation.failed(null, 1);
            fail("没有失败码的「失败」到不了客户端（回包里没有 resultConst），必须当场抛");
        } catch (IllegalArgumentException expected) {
            assertTrue("报错要点名缺什么：" + expected.getMessage(),
                    expected.getMessage().contains("resultConst"));
        }
    }

    /** 一个最小 sessionHandle：本用例不关心绑定，只需要一个非 null 的句柄。 */
    private static LoginSessionHandle newHandle() {
        Session session = (Session) Proxy.newProxyInstance(
                LocalRegisterDriverTest.class.getClassLoader(),
                new Class<?>[] {Session.class},
                (proxy, method, args) -> {
                    if ("getSessionIdKey".equals(method.getName())) {
                        return 1;
                    }
                    return null;
                });
        return LoginSessionHandle.of(session);
    }

    /** 只记录调用的编排替身（实现的是<b>自有</b>契约）。 */
    private static final class RecordingPlan implements LoginRegisterPlan {

        LoginRegisterPlan.Validation validation = LoginRegisterPlan.Validation.OK;
        RuntimeException validateThrows;
        boolean registerCalled;
        LoginSessionHandle rejectedHandle;
        ResultConst rejectedResultConst;
        int rejectedTextUId;
        LoginSessionHandle registeredHandle;
        String registeredPreMachineLocation;

        @Override
        public Validation validate(LoginSessionHandle sessionHandle) {
            if (validateThrows != null) {
                throw validateThrows;
            }
            return validation;
        }

        @Override
        public void onRejected(LoginSessionHandle sessionHandle, ResultConst resultConst, int failTextUId) {
            this.rejectedHandle = sessionHandle;
            this.rejectedResultConst = resultConst;
            this.rejectedTextUId = failTextUId;
        }

        @Override
        public void register(LoginSessionHandle sessionHandle, String preMachineLocationInfo) {
            this.registerCalled = true;
            this.registeredHandle = sessionHandle;
            this.registeredPreMachineLocation = preMachineLocationInfo;
        }
    }
}
