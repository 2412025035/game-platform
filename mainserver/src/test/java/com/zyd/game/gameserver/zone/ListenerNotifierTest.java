package com.zyd.game.gameserver.zone;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * {@link ListenerNotifier} 的两条语义（纯逻辑，不连库、不启引擎）。
 *
 * <h2>为什么值得单独测</h2>
 * 这两条都是"出问题时才发现写错"的类型，而它们恰好是"某个监听器抛异常"这种低频路径：
 * <ul>
 *   <li><b>单个监听器抛异常不影响其它监听器</b> —— 写错的表现是"某个玩法模块的监听器一抛，
 *       后面所有模块都收不到通知"，而正常运行时完全看不出来；</li>
 *   <li><b>销毁逆序</b> —— 写错的表现是"关闭时先销毁被依赖方"，A 在销毁里碰到已释放的资源。</li>
 * </ul>
 *
 * <p>2026-12-01 起广播器不再包追踪代理（监听器接口收敛成 {@code ZoneLifecycleListener}），
 * 所以这里只钉上面两条 + 注册计数。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ListenerNotifier#notifySafely} 的 {@code catch (Throwable)} 去掉 →
 * {@link #oneListenerThrowingDoesNotStopTheOthers()} 红（第二个监听器收不到通知）。
 */
public class ListenerNotifierTest {

    /** 最小监听器接口。 */
    interface Probe {

        void beforeProbe(String subject);

        void onProbe(String subject);

        void afterProbe(String subject);
    }

    /** 空实现基类（模拟 {@code default} 空方法：实现方只覆写关心的钩子）。 */
    static class SimpleProbe implements Probe {

        @Override
        public void beforeProbe(String subject) {
        }

        @Override
        public void onProbe(String subject) {
        }

        @Override
        public void afterProbe(String subject) {
        }
    }

    /** 记录自己被通知了哪些回调。 */
    static class RecordingProbe extends SimpleProbe {

        private final String name;

        private final List<String> events;

        RecordingProbe(String name, List<String> events) {
            this.name = name;
            this.events = events;
        }

        @Override
        public void onProbe(String subject) {
            events.add(name + ":on:" + subject);
        }

        @Override
        public void beforeProbe(String subject) {
            events.add(name + ":before:" + subject);
        }

        @Override
        public void afterProbe(String subject) {
            events.add(name + ":after:" + subject);
        }
    }

    private static ListenerNotifier<Probe> notifier(List<String> events, String... names) {
        ListenerNotifier<Probe> notifier = new ListenerNotifier<Probe>("<Probe>");
        for (String name : names) {
            notifier.add(new RecordingProbe(name, events));
        }
        return notifier;
    }

    @Test
    public void forwardNotifiesInRegistrationOrder() {
        List<String> events = new ArrayList<String>();
        ListenerNotifier<Probe> notifier = notifier(events, "a", "b", "c");

        notifier.forward("onProbe", "s", probe -> probe.onProbe("s"));

        assertEquals(List.of("a:on:s", "b:on:s", "c:on:s"), events);
    }

    @Test
    public void reverseNotifiesInReverseOrder() {
        List<String> events = new ArrayList<String>();
        ListenerNotifier<Probe> notifier = notifier(events, "a", "b", "c");

        notifier.reverse("afterProbe", "s", probe -> probe.afterProbe("s"));

        assertEquals("销毁逆序：最后注册的最先收到", List.of("c:after:s", "b:after:s", "a:after:s"), events);
    }

    @Test
    public void oneListenerThrowingDoesNotStopTheOthers() {
        List<String> events = new ArrayList<String>();
        ListenerNotifier<Probe> notifier = new ListenerNotifier<Probe>("<Probe>");
        notifier.add(new SimpleProbe() {
            @Override
            public void onProbe(String subject) {
                events.add("boom:on:" + subject);
                throw new IllegalStateException("监听器自己炸了");
            }
        });
        notifier.add(new RecordingProbe("tail", events));

        notifier.forward("onProbe", "s", probe -> probe.onProbe("s"));

        assertEquals("炸掉的那个自己也记了一条，后面的必须仍然收到",
                List.of("boom:on:s", "tail:on:s"), events);
    }

    @Test
    public void errorFromAListenerAlsoDoesNotStopTheOthers() {
        List<String> events = new ArrayList<String>();
        ListenerNotifier<Probe> notifier = new ListenerNotifier<Probe>("<Probe>");
        notifier.add(new SimpleProbe() {
            @Override
            public void onProbe(String subject) {
                throw new StackOverflowError("模拟 Error（不是 Exception）");
            }
        });
        notifier.add(new RecordingProbe("tail", events));
        notifier.forward("onProbe", "s", probe -> probe.onProbe("s"));

        assertEquals("catch 必须是 Throwable：Error 同样不该让后面的监听器失联",
                List.of("tail:on:s"), events);
    }

    @Test
    public void noListenersIsANoOp() {
        ListenerNotifier<Probe> notifier = new ListenerNotifier<Probe>("<Probe>");
        notifier.forward("onProbe", "s", probe -> probe.onProbe("s"));
        notifier.reverse("afterProbe", "s", probe -> probe.afterProbe("s"));
        assertEquals(0, notifier.size());
    }

    @Test
    public void registeredListenersAreCounted() {
        ListenerNotifier<Probe> notifier = notifier(new ArrayList<String>(), "a", "b");
        assertEquals("size 直接回答「有没有人订阅」——原先靠追踪代理打日志才能回答的问题", 2, notifier.size());
    }
}
