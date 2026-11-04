package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorEntryTestAccess;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ManagedActor;
import com.zyd.game.actor.pool.ModuleActorEntry;
import com.zyd.game.actor.pool.StatefulModuleActorEntry;

import org.junit.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 模块契约回归：<b>一个 module 只能有一个入口类、一种 actor 类型</b>。
 * <p>
 * 这条契约是有状态入口注入类型安全的前提（泛型在运行期被擦除，框架无法自行判断 {@code A}）。
 * 以前它只写在注释里，而代码是反向的：同 module 二次登记会<b>静默覆盖</b> actor 工厂，未登记的 module 会
 * <b>静默回退</b>到全局档位（档位、模块许可、邮箱参数一起退化成默认值）。本用例锁住新的 fail-fast 语义，
 * 以及入口侧"type 段自检"（{@link ModuleActorEntry#requireActorType}）这条可诊断的护栏。
 * <p>
 * 说明：<b>工厂产出类型不符</b>这件事在良好类型下不可达（{@code createActor} 的返回类型就是 {@code A}，
 * 类型令牌也要求 {@code Class<A>}，编译器都挡得住）；因此这里不去构造"原始类型绕过"的怪例，
 * 只覆盖真实可达的三类失败：入口类冲突、模块未登记、key 的 type 段不符。
 */
public class ActorModuleContractTest {
    private static final String CONFLICT_MODULE = "actortest-contract-conflict";
    private static final String SAME_CLASS_MODULE = "actortest-contract-same-class";
    private static final String UNREGISTERED_MODULE = "actortest-contract-unregistered";
    private static final String TYPE_ASSERT_MODULE = "actortest-contract-type-assert";
    private static final String TYPE_TEAM = "team";
    private static final String TYPE_USER = "user";

    /**
     * 同一 module 被<b>另一个入口类</b>登记：必须直接失败（否则工厂被悄悄换掉，注入类型不再可信）。
     */
    @Test
    public void shouldRejectSecondEntryClassForSameModule() {
        new FirstContractEntry();

        try {
            new SecondContractEntry();
            fail("同一 module 被另一个入口类登记必须直接失败");
        } catch (IllegalStateException expected) {
            String message = String.valueOf(expected.getMessage());
            assertTrue("报错必须点名 module：" + message, message.contains(CONFLICT_MODULE));
            assertTrue("报错必须点名已绑定的入口类：" + message, message.contains(FirstContractEntry.class.getName()));
            assertTrue("报错必须点名新的入口类：" + message, message.contains(SecondContractEntry.class.getName()));
        }
    }

    /**
     * 同一入口类的重复登记（多实例 / 启动期 bootstrap）必须被允许，且模块仍然可用。
     */
    @Test(timeout = 60_000L)
    public void shouldAllowReRegisteringSameEntryClass() throws Exception {
        SameClassEntry first = new SameClassEntry();
        SameClassEntry second = new SameClassEntry();
        first.ensureRegistered();
        second.ensureRegistered();

        CompletableFuture<Integer> result = ActorEntryTestAccess.invokeCritical(first, SameClassEntry.key(1L), () -> 1);
        assertEquals("重复登记后模块必须仍然可路由", 1,
                result.get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS).intValue());
    }

    /**
     * 未登记 module 的提交：必须直接失败，并带上 module 与 actorId（不再静默回退到全局档位）。
     */
    @Test
    public void shouldFailFastWhenModuleNotRegistered() {
        ActorKey key = ActorKey.of(UNREGISTERED_MODULE, TYPE_TEAM, 1L);

        try {
            ActorManager.INSTANCE.submit(key, () -> {
            });
            fail("未登记 module 的提交必须直接失败");
        } catch (IllegalStateException expected) {
            String message = String.valueOf(expected.getMessage());
            assertTrue("报错必须点名 module：" + message, message.contains(UNREGISTERED_MODULE));
            assertTrue("报错必须带上 actorId 便于定位：" + message, message.contains(key.encode()));
        }
    }

    /**
     * actorId 的 type 段与入口声明不符：入口必须立刻失败（这就是取代"按 type 分派 + 强转"的机制）。
     */
    @Test(timeout = 60_000L)
    public void shouldRejectKeyWithUnexpectedTypeSegment() {
        TypeAssertingEntry entry = new TypeAssertingEntry();
        ActorKey wrongTypeKey = ActorKey.of(TYPE_ASSERT_MODULE, TYPE_USER, 1L);

        try {
            ActorEntryTestAccess.invokeActorCritical(entry, wrongTypeKey, ContractActor::name)
                    .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            fail("type 段不符必须失败");
        } catch (ExecutionException e) {
            String chain = describeCauseChain(e.getCause());
            assertTrue("报错必须带上 actorId：" + chain, chain.contains(wrongTypeKey.encode()));
            assertTrue("报错必须给出期望的 type：" + chain, chain.contains("expectedType=" + TYPE_TEAM));
        } catch (Exception e) {
            fail("期望以异常完成 future，实际抛出 " + e);
        }
    }

    /**
     * type 段相符时一切正常（对照组，避免上面的用例只是"任何情况都失败"）。
     */
    @Test(timeout = 60_000L)
    public void shouldAcceptKeyWithDeclaredTypeSegment() throws Exception {
        TypeAssertingEntry entry = new TypeAssertingEntry();

        CompletableFuture<String> result = ActorEntryTestAccess.invokeActorCritical(entry, 
                ActorKey.of(TYPE_ASSERT_MODULE, TYPE_TEAM, 9L), ContractActor::name);

        assertEquals("declared", result.get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    private static String describeCauseChain(Throwable cause) {
        assertNotNull("异常必须携带原因链", cause);
        StringBuilder sb = new StringBuilder();
        for (Throwable t = cause; t != null; t = t.getCause()) {
            sb.append(t.getClass().getName()).append(": ").append(t.getMessage()).append(" | ");
        }
        return sb.toString();
    }

    /**
     * 声明 GLOBAL 档位的入口，用于模块冲突校验。
     */
    private static final class FirstContractEntry extends ModuleActorEntry {
        private FirstContractEntry() {
            super(CONFLICT_MODULE, 2);
        }
    }

    /**
     * 与 {@link FirstContractEntry} 抢同一个 module 的另一个入口类。
     */
    private static final class SecondContractEntry extends ModuleActorEntry {
        private SecondContractEntry() {
            super(CONFLICT_MODULE, 2);
        }
    }

    /**
     * 同一入口类反复实例化（模拟"启动期 bootstrap + 业务首次访问"各自触发一次登记）。
     */
    private static final class SameClassEntry extends ModuleActorEntry {
        private SameClassEntry() {
            super(SAME_CLASS_MODULE, 2);
        }

        private static ActorKey key(long id) {
            return ActorKey.of(SAME_CLASS_MODULE, TYPE_TEAM, id);
        }
    }

    /**
     * 会自检 type 段的有状态入口（生产模块的写法：{@code createActor} 第一行调用
     * {@link ModuleActorEntry#requireActorType}）。
     */
    private static final class TypeAssertingEntry extends StatefulModuleActorEntry<ContractActor> {
        private TypeAssertingEntry() {
            super(TYPE_ASSERT_MODULE, ActorRuntimeProfile.GLOBAL, ContractActor.class, 2);
        }

        @Override
        protected ContractActor createActor(ActorKey actorKey) {
            requireActorType(actorKey, TYPE_TEAM);
            return new ContractActor();
        }
    }

    /**
     * 测试用业务 actor。
     */
    static class ContractActor extends ManagedActor {
        String name() {
            return "declared";
        }
    }
}
