package com.zyd.game.engine.api.event;

import java.util.Iterator;

/**
 * 事件分发策略接口：我把"怎么分发"留给实现（同步 / 线程池 / 按会话分片），总线只管匹配。
 * <p>
 * 不同的实现可以决定分发方式：
 * <ul>
 *   <li>同步直接调用</li>
 *   <li>提交到线程池异步执行</li>
 *   <li>按会话分片到特定Worker线程执行</li>
 * </ul>
 */
@FunctionalInterface
public interface EventDispatcher {
    void dispatch(Object event, Iterator<EventSubscriber> subscribers);
}