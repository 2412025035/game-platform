package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.util.List;

import org.junit.Test;

import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.risk.CommandClass;

/**
 * <b>全覆盖守卫</b>：每个注册了指令的监听器类都必须有类级 {@link CommandClass}。
 *
 * <h2>为什么按类检查，而不是按方法</h2>
 * 类级注解一次覆盖整个模块，方法级只留给例外。要求每个方法都标注会把「模块级的事实」
 * 重复写 N 遍，既啰嗦又容易漏。
 *
 * <h2>为什么是失败而不是线上拦截</h2>
 * 运行期未分类一律放行（fail-open，不能误伤玩家）。漏标只能在这里暴露：
 * 新增监听器忘了加注解，编译测试就红。
 *
 * <p>新增监听器时把它加到 {@link #LISTENER_CLASSES}；这是唯一需要手工维护的清单，
 * 它本身就是「这个类已经被审阅过」的声明。
 */
public class CommandClassificationCoverageTest {

    /** 通过 {@code ExtensionManager#addListeners} 注册的全部监听器类。 */
    private static final List<Class<?>> LISTENER_CLASSES = List.of(
            com.zyd.game.gameserver.user.UserCommandListeners.class,
            com.zyd.game.gameserver.module.activity.ConfigHandshakeListeners.class,
            com.zyd.game.gameserver.user.mail.MailListeners.class,
            com.zyd.game.gameserver.module.room.RoomCommandListeners.class,
            com.zyd.game.gameserver.module.match.MatchCommandListeners.class);

    @Test
    public void everyListenerClassDeclaresItsCommandClass() {
        for (Class<?> clazz : LISTENER_CLASSES) {
            assertTrue("监听器缺少类级 @CommandClass：" + clazz.getName(),
                    clazz.isAnnotationPresent(CommandClass.class));
        }
    }

    @Test
    public void everyCommandInAListenerIsRegistered() {
        for (Class<?> clazz : LISTENER_CLASSES) {
            RiskCommandRegistry registry = new RiskCommandRegistry();
            registry.register(instantiate(clazz));
            for (Method method : clazz.getDeclaredMethods()) {
                ListenCmdPbRequest listen = method.getAnnotation(ListenCmdPbRequest.class);
                if (listen != null) {
                    assertTrue("指令未登记：" + clazz.getSimpleName() + "#" + method.getName()
                                    + " cmd=" + listen.value(),
                            registry.typeOf(listen.value()).isPresent());
                }
            }
        }
    }

    /** 监听器的构造参数都为 {@code null} 即可：本用例只读注解，不调用业务。 */
    private static Object instantiate(Class<?> clazz) {
        try {
            var constructor = clazz.getConstructors()[0];
            Object[] args = new Object[constructor.getParameterCount()];
            return constructor.newInstance(args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法构造监听器：" + clazz.getName(), e);
        }
    }
}
