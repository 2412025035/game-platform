package com.zyd.game.engine.session;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.engine.api.session.Session;

/**
 * P2-4：{@link MonotonicMsgSeqGenerator} 必须<b>按会话独立</b>、单调递增，且可指定起点。
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code getAndIncrement()} 改成 {@code get()}（不推进），
 * {@link #sequenceIncrementsPerSession()} 失败。
 *
 * <p>并发约定：JUnit 默认单线程；会话用最小代理（只实现属性表）。
 */
public class MonotonicMsgSeqGeneratorTest {

    @Test
    public void sequenceIncrementsPerSession() {
        MonotonicMsgSeqGenerator generator = MonotonicMsgSeqGenerator.startingAtZero();
        Session session = session();

        assertEquals(0, generator.nextMsgSeq(session));
        assertEquals(1, generator.nextMsgSeq(session));
        assertEquals(2, generator.nextMsgSeq(session));
    }

    @Test
    public void differentSessionsHaveIndependentCounters() {
        MonotonicMsgSeqGenerator generator = MonotonicMsgSeqGenerator.startingAtZero();
        Session first = session();
        Session second = session();

        assertEquals(0, generator.nextMsgSeq(first));
        assertEquals(0, generator.nextMsgSeq(second));
        assertEquals(1, generator.nextMsgSeq(first));
        assertEquals(1, generator.nextMsgSeq(second));
    }

    @Test
    public void startValueIsHonoured() {
        MonotonicMsgSeqGenerator generator = new MonotonicMsgSeqGenerator(5);
        Session session = session();

        assertEquals(5, generator.nextMsgSeq(session));
        assertEquals(6, generator.nextMsgSeq(session));
    }

    /** 只实现属性表的最小会话（序号生成器只用到 get/setPropValue）。 */
    private static Session session() {
        Map<Class<?>, Object> props = new HashMap<Class<?>, Object>();
        return (Session) Proxy.newProxyInstance(MonotonicMsgSeqGeneratorTest.class.getClassLoader(),
                new Class<?>[]{Session.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPropValue":
                            return props.get(args[0]);
                        case "setPropValue":
                            props.put((Class<?>) args[0], args[1]);
                            return null;
                        case "removePropValue":
                            props.remove(args[0]);
                            return null;
                        default:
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
                    }
                });
    }
}
