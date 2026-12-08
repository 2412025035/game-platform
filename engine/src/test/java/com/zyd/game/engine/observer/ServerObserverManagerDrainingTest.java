package com.zyd.game.engine.observer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.observer.ServerObserver;

/**
 * P2-2：{@code onServerDraining()} 必须按<b>注册顺序</b>转发给全部观察者，
 * 且<b>一个观察者抛异常不能挡住其余</b>（停服不能被一个观察者卡住）。
 *
 * <p>1:1 敏感性验证：把 {@code ServerObserverManager.onServerDraining} 改成"第一个观察者抛异常就直接返回"，
 * {@link #throwingObserverDoesNotStopTheOthers()} 失败。
 *
 * <p>并发约定：JUnit 默认单线程；只构造引擎，不执行任何阶段。
 */
public class ServerObserverManagerDrainingTest {

    @Test
    public void drainingIsForwardedToAllObserversInRegistrationOrder() {
        ServerObserverManager manager = new ServerObserverManager(new GameServerEngine());
        List<String> seen = new ArrayList<String>();
        manager.addObserver(recording(seen, "first", false));
        manager.addObserver(recording(seen, "second", false));

        manager.onServerDraining();

        assertEquals("onServerDraining 必须按注册顺序通知全部观察者",
                Arrays.asList("first:draining", "second:draining"), seen);
    }

    @Test
    public void throwingObserverDoesNotStopTheOthers() {
        ServerObserverManager manager = new ServerObserverManager(new GameServerEngine());
        List<String> seen = new ArrayList<String>();
        manager.addObserver(recording(seen, "boom", true));
        manager.addObserver(recording(seen, "after", false));

        manager.onServerDraining();

        assertTrue("前面的观察者抛异常后，后面的观察者仍必须收到 onServerDraining：" + seen,
                seen.contains("after:draining"));
    }

    private static ServerObserver recording(List<String> seen, String name, boolean throwing) {
        return new ServerObserver() {
            @Override
            public void onServerDraining() {
                seen.add(name + ":draining");
                if (throwing) {
                    throw new IllegalStateException("boom-" + name);
                }
            }
        };
    }
}
