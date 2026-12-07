package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Assume;
import org.junit.Test;

import com.zyd.game.engine.config.SystemPropertyKeys;

import io.netty.channel.epoll.Epoll;

/**
 * {@link TransportEventLoopGroups} 的<b>引用计数</b>语义。
 *
 * <p>
 * <b>为什么必须有这一条</b>：共享 event loop 组省的是线程，但代价是"关自己 ≠ 关组"——
 * 关错方向的后果都很重，而且都不报错：
 * <ul>
 * <li><b>提前关组</b>（第一个 {@code release()} 就关）：另一个还在服务的引擎的连接会被一起断掉
 * （{@code MultiTransportServeTest} 会失败，但那条用例跑到那一步要几秒，定位不如这里直接）；</li>
 * <li><b>该关不关</b>（计数不归零）：计数永远回不到 0，组再也不会被关闭，
 * 事件循环线程与 direct buffer 一直不释放 —— 这条路径<b>不报错也不失败</b>，
 * 只有线程数/内存能看出来（2026-10-14 注入实测：泄漏的组照样跑完、surefire 正常退出）；</li>
 * <li><b>复用已关的组</b>：{@code EventLoopGroup} 一旦 shutdown 就不能再用，
 * 归零后必须丢掉引用、下次重新建 —— 否则"同一 JVM 里先关再起一个新引擎"会失败。</li>
 * </ul>
 *
 * <p>
 * <b>敏感性验证（1:1）</b>：把 {@link TransportEventLoopGroups#release()} 里的
 * {@code if (refCount > 0) return;} 删掉（即"第一个归还者就关组"）→
 * {@link #oneReleaseKeepsTheGroupAliveForOtherHolders()} 失败；
 * 把 {@code if (this != current)} 那段守卫删掉（盲目减计数）→
 * {@link #releasingAStaleHolderDoesNotTouchTheCurrentGroup()} 失败。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；每个用例都必须把取得的引用<b>全部</b>归还，
 * 否则会给后续用例留下一个活着的组（本类只有 5 条用例，但泄漏会跨类影响）。
 * 组是<b>进程级单例</b>，所以断言都写成"相对本次取得的引用"的形式，不假设自己是唯一使用者。
 */
public class TransportEventLoopGroupsTest {

    /**
     * 同一个 JVM 里的多个传输引擎必须拿到<b>同一组</b> event loop。
     * <p>
     * 这正是"省线程"的来源：不是把线程数调小，而是让 N 个引擎复用同一组。
     */
    @Test
    public void twoAcquiresShareTheSameGroup() {
        TransportEventLoopGroups first = TransportEventLoopGroups.acquire();
        TransportEventLoopGroups second = TransportEventLoopGroups.acquire();
        try {
            assertSame("两次 acquire 必须拿到同一个实例（各起一组就等于没共享）", first, second);
        } finally {
            release(first, second);
        }
    }

    /**
     * 还有别的使用者时，归还一次<b>不能</b>关组。
     * <p>
     * 这是"TCP 与 WebSocket 同时服务"能否成立的关键：关掉 WebSocket 引擎不能把 TCP 引擎一起关掉。
     */
    @Test
    public void oneReleaseKeepsTheGroupAliveForOtherHolders() {
        TransportEventLoopGroups first = TransportEventLoopGroups.acquire();
        TransportEventLoopGroups second = TransportEventLoopGroups.acquire();
        try {
            first.release();
            assertFalse("还有使用者时不能关 boss 组（会把另一个还在服务的引擎一起关掉）",
                    second.boss().isShuttingDown());
            assertFalse("还有使用者时不能关 worker 组",
                    second.worker().isShuttingDown());
        } finally {
            release(second);
        }
    }

    /**
     * 最后一个使用者归还后必须真的关组（否则线程泄漏，JVM 关不掉）。
     * <p>
     * <b>失败时先看日志</b>：若出现 "release 的不是当前共享组"，说明同 JVM 里有别的代码
     * 泄漏了引用（acquire 没配对 release），本用例的失败只是<b>症状</b>。
     */
    @Test
    public void lastReleaseShutsDownTheGroup() {
        TransportEventLoopGroups groups = TransportEventLoopGroups.acquire();
        groups.release();
        assertTrue("最后一个使用者归还后必须关 boss 组", groups.boss().isShuttingDown());
        assertTrue("最后一个使用者归还后必须关 worker 组", groups.worker().isShuttingDown());
    }

    /**
     * 计数归零后，下次 acquire 必须拿到<b>新</b>实例。
     * <p>
     * Netty 的 {@code EventLoopGroup} shutdown 之后不能再用来 bind，所以"先关引擎再起一个"
     * 只能靠新建一组。
     */
    @Test
    public void reacquireAfterFullReleaseCreatesANewGroup() {
        TransportEventLoopGroups first = TransportEventLoopGroups.acquire();
        first.release();
        TransportEventLoopGroups second = TransportEventLoopGroups.acquire();
        try {
            assertNotSame("已 shutdown 的组不能复用，归零后必须新建", first, second);
        } finally {
            release(second);
        }
    }

    /**
     * 过期持有者（自己那份已经归还过）再次归还时，只告警、<b>不动</b>当前共享组。
     * <p>
     * 盲目减计数会把新组的计数减到 0 → 新组被提前关掉，而调用方看起来"只是多调了一次 release"。
     */
    @Test
    public void releasingAStaleHolderDoesNotTouchTheCurrentGroup() {
        TransportEventLoopGroups stale = TransportEventLoopGroups.acquire();
        stale.release();
        TransportEventLoopGroups current = TransportEventLoopGroups.acquire();
        TransportEventLoopGroups extraAcquire = null;
        try {
            stale.release();
            extraAcquire = TransportEventLoopGroups.acquire();
            assertSame("过期 release 不能动新组：计数被误减到 0 会让新组被提前关掉，"
                    + "于是这里拿到的是一个新建的实例", current, extraAcquire);
        } finally {
            if (extraAcquire != null) {
                extraAcquire.release();
            }
            release(current);
        }
    }

    /**
     * <b>选哪个传输实现必须由 Netty 的可用性决定，不能写死</b>（2026-10-20 加，跨平台）。
     * <p>
     * 开发机是 Windows（没有 epoll → NIO），生产是 Linux（有 epoll → 原生传输）。
     * 这条断言在两种平台上都成立，守的是"别把 {@code epoll} 写死成 true/false"——
     * 写死的后果很隐蔽：Windows 上写死 true 会启动期就炸（能发现），
     * Linux 上写死 false 则<b>静默降级成 NIO</b>（功能正常、只是慢一截，配置与日志都正常），
     * 于是压测数字与配置对不上，排查方向会跑到"是不是参数配错了"。
     * <p>
     * 另外：生产上如果 {@code netty.epoll.classifier} 与目标架构不一致（x86_64 / aarch64），
     * {@code Epoll.isAvailable()} 也是 false —— 那时启动日志里会打出"epoll=false：已回退 NIO"与原因
     * （见 {@link TransportEventLoopGroups#acquire()}），这条用例只保证"选择跟着可用性走"。
     */
    @Test
    public void epollSelectionFollowsNettyAvailability() {
        TransportEventLoopGroups groups = TransportEventLoopGroups.acquire();
        try {
            assertEquals("event loop 组选的实现必须与 Epoll.isAvailable() 一致"
                            + "（写死任何一边都会在另一个平台上静默降级或启动失败）",
                    io.netty.channel.epoll.Epoll.isAvailable(), groups.isEpoll());
        } finally {
            groups.release();
        }
    }

    /**
     * <b>强制 {@code nio}：即使机器有 epoll 也必须走 NIO</b>（2026-10-27 加）。
     * <p>
     * 这是"epoll vs NIO"对照实验的<b>对照组开关</b>：要回答"epoll 快多少"，必须同一内核下
     * 只换实现。没有它就只能拿"Windows/NIO"与"Linux/epoll"相减，而那量的是虚拟化差别
     * （实测踩到：35 197 vs 27 161 往返/秒，见 {@code platform-results/2026-10-27_wsl-epoll-correctness/}）。
     * <p>
     * 判据在两种平台上都成立：Windows 上本来就没有 epoll，这条退化成"auto 也是 NIO"；
     * Linux 上才是真对照（否则两者都是 epoll，开关等于没写）。
     */
    @Test
    public void forcedNioWinsEvenWhenEpollIsAvailable() {
        String original = System.getProperty(SystemPropertyKeys.TRANSPORT_IMPL);
        // 先把共享组放干净：acquire() 会复用已存在的组，而那个组的实现已经定了 ——
        // 不清掉的话这条用例会拿到上一组，断言与开关无关。
        TransportEventLoopGroups stale = TransportEventLoopGroups.acquire();
        stale.release();
        System.setProperty(SystemPropertyKeys.TRANSPORT_IMPL, "nio");
        TransportEventLoopGroups groups = null;
        try {
            groups = TransportEventLoopGroups.acquire();
            assertFalse("强制 nio 时即使 Epoll.isAvailable()=true 也必须走 NIO（对照组的意义就在这里）",
                    groups.isEpoll());
        } finally {
            if (groups != null) {
                groups.release();
            }
            restoreTransportImpl(original);
        }
    }

    /**
     * <b>强制 {@code epoll} 但本机取不到 → 启动期失败</b>，报错点名键与原因。
     * <p>
     * 为什么不回退：静默降级会让"我在量 epoll"变成一句假前提 —— 实验跑完了、数字有了、
     * 而它其实是 NIO 的数字。这条只在<b>没有 epoll 的平台</b>上可验（Windows）。
     */
    @Test
    public void forcedEpollWithoutNativeLibraryFailsStartup() {
        Assume.assumeFalse("本机有 epoll（Linux），这条反例不适用", Epoll.isAvailable());
        String original = System.getProperty(SystemPropertyKeys.TRANSPORT_IMPL);
        TransportEventLoopGroups stale = TransportEventLoopGroups.acquire();
        stale.release();
        System.setProperty(SystemPropertyKeys.TRANSPORT_IMPL, "epoll");
        try {
            TransportEventLoopGroups.acquire();
            fail("取不到 epoll 却强制 epoll 时必须启动期失败（静默回退 = 假前提）");
        } catch (IllegalStateException expected) {
            assertTrue("报错必须点名这个键，实际：" + expected.getMessage(),
                    expected.getMessage().contains(SystemPropertyKeys.TRANSPORT_IMPL));
            assertTrue("报错必须带出取不到 epoll 的原因，实际：" + expected.getMessage(),
                    expected.getMessage().contains("epoll"));
        } finally {
            restoreTransportImpl(original);
        }
    }

    /**
     * 拼错的取值必须失败，不能静默当 {@code auto}。
     * <p>
     * 静默当 auto 的后果：一次"我以为在测 epoll"的实验悄悄变成 auto，而结果看起来完全正常。
     */
    @Test
    public void unknownTransportImplFailsStartup() {
        String original = System.getProperty(SystemPropertyKeys.TRANSPORT_IMPL);
        TransportEventLoopGroups stale = TransportEventLoopGroups.acquire();
        stale.release();
        System.setProperty(SystemPropertyKeys.TRANSPORT_IMPL, "epol");
        try {
            TransportEventLoopGroups.acquire();
            fail("非法取值必须启动期失败（静默当 auto 会让实验悄悄变成另一个档）");
        } catch (IllegalStateException expected) {
            assertTrue("报错要列出合法取值，实际：" + expected.getMessage(),
                    expected.getMessage().contains("auto") && expected.getMessage().contains("epoll"));
        } finally {
            restoreTransportImpl(original);
        }
    }

    /**
     * <b>P1-1：首次创建时必须使用配置指定的 worker 线程数</b>。
     * <p>
     * 判据取「组里的 executor 个数」而不是真实线程数：Netty 在构造组时就把全部 executor 建好了，
     * 这个数字就是配置值（真实线程是"用到才起"）。组是进程级单例，所以先把共享组放干净。
     */
    @Test
    public void explicitWorkerThreadsAreUsedOnFirstCreation() {
        TransportEventLoopGroups stale = TransportEventLoopGroups.acquire();
        stale.release();

        TransportEventLoopGroups groups = TransportEventLoopGroups.acquire(2);
        try {
            assertEquals("首次创建时必须使用 ioWorkerThreads 指定的 worker 线程数（2）",
                    2, executorCount(groups.worker()));
            assertEquals("boss 线程数固定为 1（它只接连接，不处理业务）",
                    com.zyd.game.engine.api.constants.ConfigConst.NIO_EVENT_LOOP_BOSS_THREAD_NUM,
                    executorCount(groups.boss()));
        } finally {
            groups.release();
        }
    }

    /**
     * <b>P1-1：非正数线程数必须启动期失败并点名键</b>。
     * <p>
     * 静默当成默认值会让「我想调成 0 个 / 写错了」变成「还是 4 个」，而配置与日志都正常。
     */
    @Test
    public void nonPositiveWorkerThreadsFailsStartup() {
        try {
            TransportEventLoopGroups.acquire(0);
            fail("worker 线程数为 0（未归一化）时必须启动期失败");
        } catch (IllegalStateException expected) {
            assertTrue("报错必须点名 ioWorkerThreads，实际：" + expected.getMessage(),
                    expected.getMessage().contains("ioWorkerThreads"));
        }
    }

    /** 组里 executor 的个数（等于构造时给的线程数）。 */
    private static int executorCount(io.netty.channel.EventLoopGroup group) {
        java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger();
        group.forEach(executor -> count.incrementAndGet());
        return count.get();
    }

    private static void restoreTransportImpl(String original) {        if (original == null) {
            System.clearProperty(SystemPropertyKeys.TRANSPORT_IMPL);
        } else {
            System.setProperty(SystemPropertyKeys.TRANSPORT_IMPL, original);
        }
    }

    /** 逐个归还；顺序无所谓（本类的用例持有的是同一个实例的多份引用）。 */
    private static void release(TransportEventLoopGroups... groups) {        for (TransportEventLoopGroups group : groups) {
            group.release();
        }
    }
}
