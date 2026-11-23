package com.zyd.game.engine.handler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.handler.MessageHandler;
import com.zyd.game.engine.api.session.Session;

/**
 * {@link ResourceReloadReport} 与 {@link MessageHandlerFactory#reloadHandlers} 的失败收集语义。
 *
 * <h2>为什么这条用例值得存在</h2>
 * 改动前 {@code reload()} 是 {@code void}：每条失败只打一条 error 日志，而管理命令
 * {@code reload_proto} 的应答<b>恒为 SUCCESS</b>。也就是说"协议资源全坏了、一条都没装上"
 * 与"全部装上"在 GM 眼里完全一样 —— 这是"跑没跑看不出来"的另一份拷贝。
 * 本用例钉住三件事：失败<b>被收集</b>、其余处理器<b>照旧重载</b>、失败<b>一定进摘要</b>。
 *
 * <h2>为什么不用真引擎</h2>
 * 真引擎要读 YAML 配置、要注入 proto 资源路径系统属性，而失败分支要的只是一个
 * "重载时抛异常"的处理器 —— 用真引擎反而测不到这条分支（真处理器只有资源坏了才会抛）。
 * 所以这里直接对处理器表驱动 {@code reloadHandlers}（包内可见，就是为了这条用例）。
 */
public class MessageHandlerFactoryReloadReportTest {

    /** 全部成功：摘要里 handlers 计数要对得上，且不能把空槽位算进去。 */
    @Test
    public void allHandlersSucceedReportsSuccess() {
        final boolean[] reloaded = new boolean[2];
        MessageHandler first = new FakeHandler((byte) 1, new Runnable() {
            @Override
            public void run() {
                reloaded[0] = true;
            }
        });
        MessageHandler second = new FakeHandler((byte) 2, new Runnable() {
            @Override
            public void run() {
                reloaded[1] = true;
            }
        });

        // 处理器表按下标 = 消息类型 byte 存放（与 MessageHandlerFactory 的建表方式一致），
        // 所以这里的空槽位就是"这个 type 没配处理器"。
        ResourceReloadReport report = MessageHandlerFactory.reloadHandlers(
                new MessageHandler[] {null, first, second});

        assertTrue("两个处理器都必须被调用", reloaded[0] && reloaded[1]);
        assertEquals("空槽位不算参与重载", 2, report.handlerCount());
        assertEquals(0, report.failureCount());
        assertTrue(report.isSuccess());
        assertEquals("handlers=2 failures=0", report.summary());
    }

    /**
     * 一个失败不影响其余：这是"一个处理器的资源坏了不该让整轮停摆"的可执行版本。
     * 同时失败必须出现在摘要里 —— 否则命令没法把它回给 GM。
     */
    @Test
    public void oneFailureIsCollectedAndOthersStillReload() {
        final boolean[] laterHandlerReloaded = new boolean[1];
        MessageHandler broken = new FakeHandler((byte) 3, new Runnable() {
            @Override
            public void run() {
                throw new IllegalStateException("描述符集路径不存在");
            }
        });
        MessageHandler later = new FakeHandler((byte) 4, new Runnable() {
            @Override
            public void run() {
                laterHandlerReloaded[0] = true;
            }
        });

        ResourceReloadReport report = MessageHandlerFactory.reloadHandlers(
                new MessageHandler[] {null, null, null, broken, later});

        assertTrue("失败之后的处理器仍必须被重载", laterHandlerReloaded[0]);
        assertEquals(2, report.handlerCount());
        assertEquals(1, report.failureCount());
        assertFalse(report.isSuccess());
        String summary = report.summary();
        assertTrue("摘要要指名失败的 type（下标即消息类型 byte）：" + summary, summary.contains("type=3"));
        assertTrue("摘要要带根因，GM 不用去翻日志：" + summary, summary.contains("描述符集路径不存在"));
    }

    /** 未启动的工厂（处理器表还没建）调用重载不能 NPE —— 关服排空阶段可能有人敲命令。 */
    @Test
    public void reloadBeforeFactoryStartedIsEmptyReport() {
        ResourceReloadReport report = MessageHandlerFactory.reloadHandlers(null);

        assertEquals(0, report.handlerCount());
        assertTrue(report.isSuccess());
        assertEquals("handlers=0 failures=0", report.summary());
    }

    /** 只实现"重载时做点什么"的处理器；其余三个抽象方法对这条用例没有意义。 */
    private static final class FakeHandler extends MessageHandler {

        private final Runnable onReload;

        FakeHandler(byte type, Runnable onReload) {
            super(type, null);
            this.onReload = onReload;
        }

        @Override
        public void start() {
        }

        @Override
        public void shutdown() {
        }

        @Override
        public void handleRequest(MyByteBuffer input, Session recipient, int inByteNum) {
        }

        @Override
        public void reloadResource() {
            onReload.run();
        }

        @Override
        public String toString() {
            return "FakeHandler(type=" + type + ")";
        }
    }
}
