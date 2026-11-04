package com.zyd.game.actor.pool.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.zyd.game.actor.pool.ActorMailboxConfig;
import com.zyd.game.actor.pool.ActorMessageLevel;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ActorShutdownDisposition;

/**
 * <b>背压：邮箱有界、满了就拒绝，且被接受的一条都不许丢</b>。
 *
 * <h2>我为什么补这条</h2>
 * {@code ActorMailbox} 的类注释把这条写成硬性语义："<b>队列满即拒绝（{@code OfferResult.FULL}），
 * 绝不无界缓冲</b>"。但在我补之前，actor 的 12 条用例里<b>没有一条碰过 FULL 分支</b>。
 * 这条路径写错的两个方向都很隐蔽：
 * <ul>
 *   <li>退化成无界缓冲 → 过载时内存涨到 OOM，而在此之前一切看起来都"正常"；</li>
 *   <li>拒绝时把队列里已有的条目一起丢掉 → 表现为"过载时丢消息"，
 *       业务侧看到的是"某几条请求凭空消失"，而不是"新请求被拒"。</li>
 * </ul>
 *
 * <h2>我为什么<b>不</b>断言"第 N 条一定被拒"</h2>
 * 我第一版就是那么写的（容量 1 → 第 3 条必须被拒），结果<b>第 3 条被接受了</b>。
 * 排查下来：邮箱满时还有一条"溢出槽"路径（{@code tryMarkOverflowQueued} /
 * {@code ActorRuntime.overflowQueueDepth()}），所以"容量"与"实际能塞几条"不是一一对应。
 * 那是<b>刻意的设计</b>（给满队列留一个"至少别丢这一条"的位置），不是缺陷 ——
 * 所以我把断言改成守<b>不变量</b>：
 * <ol>
 *   <li>在有限次提交内<b>一定会出现拒绝</b>（否则就是无界缓冲）；</li>
 *   <li>拒绝之后，<b>已被接受的每一条都会按序执行完</b>（否则就是"拒绝顺手丢消息"）。</li>
 * </ol>
 * 这样用例既不受"容量/溢出槽"实现细节影响，又恰好守住了真正重要的事。
 *
 * <h2>我怎么做到确定性</h2>
 * 自己造一个 runtime（{@code ActorRuntimeFactory.createRuntime}，包内可见），
 * 把探针 actor 的容量钉成 1，然后用一个闩把第一条任务卡在执行中，再连续提交直到被拒 ——
 * 全程只等闩，不用 {@code Thread.sleep} 猜时序。
 *
 * <h2>为什么必须自己 shutdown</h2>
 * 这个 runtime 是本用例 new 的（不是进程级单例），不关会留下 dispatcher 与邮箱回收线程。
 * 但<b>不要</b>去关进程级单例（那会让同 JVM 后续用例全红，见 {@code ActorRuntimeSmokeTest} 的注释）。
 *
 * <h2>敏感性验证（1:1）</h2>
 * 把 {@code ActorMailbox.offer} 里的 {@code if (!queue.offer(item))} 改成无条件入队
 * （即"永不拒绝"）→ 本用例在"必须在有限次提交内出现拒绝"处失败；
 * 把拒绝路径改成先 {@code queue.clear()} 再返回 FULL → 顺序/条数断言失败。
 */
public class ActorMailboxBackpressureTest {

    private static final String ACTOR_ID = "actor_backpressure_probe";
    private static final long WAIT_SECONDS = 15L;

    /** 探针最多试这么多次提交；到上限还没被拒，就说明队列是无界的。 */
    private static final int MAX_SUBMISSIONS = 64;

    @Test
    public void mailboxIsBoundedAndAcceptedItemsAreNeverLost() throws Exception {
        ActorRuntime runtime = ActorRuntimeFactory.createRuntime(ActorRuntimeProfile.GLOBAL);
        try {
            ModulePermitGate gate = new ModulePermitGate(8);
            runtime.setMailboxConfigResolver(actorId -> ACTOR_ID.equals(actorId)
                    ? new ActorMailboxConfig(null, 1, gate, null)
                    : ActorMailboxConfig.DEFAULT);

            CountDownLatch firstStarted = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            CountDownLatch firstDone = new CountDownLatch(1);
            List<Integer> order = Collections.synchronizedList(new ArrayList<Integer>());
            List<CountDownLatch> done = new ArrayList<CountDownLatch>();
            done.add(firstDone);

            runtime.submit(ACTOR_ID, () -> {
                firstStarted.countDown();
                awaitQuietly(releaseFirst);
                order.add(1);
                firstDone.countDown();
            }, ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);

            assertTrue("第 1 条任务没有开始执行（runtime 没调度起来？）",
                    firstStarted.await(WAIT_SECONDS, TimeUnit.SECONDS));

            // 第 1 条占着执行位，后面的都只能排队 —— 一直提交到被拒为止。
            int accepted = 1;
            String rejectionMessage = null;
            for (int seq = 2; seq <= MAX_SUBMISSIONS; seq++) {
                final int value = seq;
                CountDownLatch latch = new CountDownLatch(1);
                try {
                    runtime.submit(ACTOR_ID, () -> {
                        order.add(value);
                        latch.countDown();
                    }, ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
                    accepted++;
                    done.add(latch);
                } catch (RejectedExecutionException e) {
                    rejectionMessage = e.getMessage();
                    break;
                }
            }

            if (rejectionMessage == null) {
                fail("在 " + MAX_SUBMISSIONS + " 次提交内都没出现拒绝 —— 邮箱是无界的（违反"
                        + "「队列满即拒绝，绝不无界缓冲」）。已接受 " + accepted + " 条。");
            }
            assertTrue("拒绝原因必须能看出是「邮箱满」，实际消息：" + rejectionMessage,
                    rejectionMessage.contains("mailbox is full"));

            releaseFirst.countDown();
            for (int i = 0; i < done.size(); i++) {
                assertTrue("第 " + (i + 1) + " 条被接受的任务没有在超时内执行完"
                                + "（拒绝时把已入队的丢了？）",
                        done.get(i).await(WAIT_SECONDS, TimeUnit.SECONDS));
            }

            assertEquals("被接受的条数必须全部执行（一条都不能少）", accepted, order.size());
            for (int i = 0; i < accepted; i++) {
                assertEquals("执行顺序必须是提交顺序（FIFO）：" + order,
                        Integer.valueOf(i + 1), order.get(i));
            }
        } finally {
            runtime.shutdownGracefully(5000L);
        }
    }

    /** 等闩；被中断时恢复标志（吞掉中断会让"卡住"变成"静默跳过"）。 */
    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
