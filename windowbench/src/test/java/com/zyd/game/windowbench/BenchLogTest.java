package com.zyd.game.windowbench;

import org.apache.logging.log4j.Logger;
import org.junit.Test;

import static org.junit.Assert.assertTrue;

/**
 * 日志设施的回归：压测里"日志是不是异步"不是风格问题 ——
 * 同步日志会把 I/O 时间算进被测路径，测出来的是"压测端写日志有多慢"。
 * <p>
 * 因此这里断言：初始化后 {@link BenchLog#isAsync()} 为真、{@link BenchLog#describe()} 如实描述、
 * 队列能被排空（{@link BenchLog#drain}）。这些是 {@code report.txt} 与 {@code report.html} 里
 * 写下"日志设施 = 异步"的依据，写错了整份留底的可信度都会被质疑。
 */
public class BenchLogTest {

    @Test
    public void initIsIdempotentAndEnablesAsyncAppender() {
        BenchLog.init();
        boolean first = BenchLog.isAsync();
        BenchLog.init();
        assertTrue("重复 init 不该改变状态（入口与工具类都会调它）", first == BenchLog.isAsync());
        assertTrue("异步 appender 必须生效：同步日志会污染被测路径的耗时。describe=" + BenchLog.describe(),
                BenchLog.isAsync());
        assertTrue("describe 要如实写出异步与关键参数（进留底用）: " + BenchLog.describe(),
                BenchLog.describe().contains("异步") && BenchLog.describe().contains("blocking=false"));
    }

    @Test
    public void loggerIsUsableAndDrainEmptiesTheQueue() {
        BenchLog.init();
        Logger log = BenchLog.of(BenchLogTest.class);
        log.info("用例日志：中文不该乱码，且异步写完后队列能被排空");
        assertTrue("drain 必须在超时前把队列排空（否则收尾时日志会丢/乱序）", BenchLog.drain(3_000L));
        assertTrue("已排空时 drain 应立刻返回 true", BenchLog.drain(0L));
    }
}
