package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorMessage;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

/**
 * ready 队列溢出回填的活性回归。
 * <p>
 * 历史缺陷：溢出邮箱回填带 {@code mailboxMap.size() < 128} 门槛 + 全量扫描，
 * 当 mailbox 数量少于门槛时溢出邮箱永远不会被回填，其消息（含关键消息）永久滞留。
 * 本用例刻意把 ready 队列压到容量 2、actor 数量压到远小于门槛，复现该场景：
 * 修复前 {@code future.get(...)} 会抛 TimeoutException。
 */
public class ActorRuntimeOverflowTest {
    /**
     * 中央 ready 队列容量：刻意压到 2，保证提交必然触发出队失败（overflow）。
     */
    private static final int READY_QUEUE_CAPACITY = 2;
    /**
     * actor 数量：刻意远小于历史门槛 128。
     */
    private static final int ACTOR_COUNT = 40;
    /**
     * 每个 actor 的消息数。
     */
    private static final int MESSAGES_PER_ACTOR = 40;

    private ActorRuntime runtime;

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    /**
     * 溢出场景下所有消息都必须被调度执行，且同一 actor 内保持提交顺序。
     */
    @Test(timeout = 90_000L)
    public void shouldExecuteAllMessagesInOrderWhenReadyQueueOverflows() throws Exception {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 8, READY_QUEUE_CAPACITY, 1024);

        List<List<CompletableFuture<Integer>>> futuresByActor = new ArrayList<>();
        for (int actor = 0; actor < ACTOR_COUNT; actor++) {
            List<CompletableFuture<Integer>> futures = new ArrayList<>();
            String actorId = "overflow:test:" + actor;
            for (int index = 0; index < MESSAGES_PER_ACTOR; index++) {
                final int value = index;
                futures.add(runtime.submit(actorId, (ActorMessage<Integer>) () -> {
                    ActorRuntimeTestSupport.sleepMillisUninterruptibly(1L);
                    return value;
                }));
            }
            futuresByActor.add(futures);
        }

        int completed = 0;
        for (int actor = 0; actor < ACTOR_COUNT; actor++) {
            List<CompletableFuture<Integer>> futures = futuresByActor.get(actor);
            for (int index = 0; index < MESSAGES_PER_ACTOR; index++) {
                Integer result = futures.get(index)
                        .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                assertNotNull("actor=" + actor + " 第 " + index + " 条消息未被调度执行（消息滞留）", result);
                assertEquals("同一 actor 内必须保持提交顺序，actor=" + actor + " 第 " + index + " 条", index,
                        result.intValue());
                completed++;
            }
        }
        assertEquals("所有消息都必须执行完成", ACTOR_COUNT * MESSAGES_PER_ACTOR, completed);
    }
}
