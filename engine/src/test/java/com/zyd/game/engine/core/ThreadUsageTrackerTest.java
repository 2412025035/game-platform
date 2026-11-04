package com.zyd.game.engine.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * 守住 {@link ThreadUsageTracker} 的<b>口径措辞</b>：输出必须明说"这是平台线程数，不是并发上限"。
 *
 * <h2>为什么一个措辞值得单独守</h2>
 * 这个数字的读者是运维，而 {@code X use N thread(s)} 这种旧措辞会被直接读成
 * "这个组件能并发 N 个"。在虚拟线程模型下这是**错的**：actor 的并发上限是
 * "档位窗口 + 模块额度"，执行体是虚拟线程，不占平台线程。
 * 误读的后果不是崩溃，而是**容量判断错**：看到线程数小就以为还有余量，
 * 实际窗口/额度已经打满（表现是"延迟突然涨"而 CPU/线程数都很低）。
 *
 * <p>
 * 所以判据是：<b>一个会被读错的数字，必须在它旁边写清它是什么</b>。
 * 用例直接断言渲染结果，而不是去抓日志 —— 抓日志要引入日志实现依赖，且措辞断言本来就是纯文本比较。
 *
 * <h2>并发约定</h2>
 * 纯函数 {@code summaryLines} + 不可变记录，无共享状态；JUnit 默认单线程。
 */
public class ThreadUsageTrackerTest {

    @Test
    public void everyOutputDeclaresItIsNotAConcurrencyLimit() {
        List<String> lines = ThreadUsageTracker.summaryLines(records("sessionScheduler", "1"), 42);

        String first = lines.get(0);
        assertTrue("第一行必须写明「这是线程数，不是并发上限」：" + first,
                first.contains("不是并发上限"));
        String last = lines.get(lines.size() - 1);
        assertTrue("最后一行必须指路到真正的并发读数（actor 窗口/额度）：" + last,
                last.contains("ActorRuntimeMonitor") && last.contains("modulePermitSnapshot"));
        assertTrue("最后一行必须解释虚拟线程为什么不占平台线程：" + last,
                last.contains("虚拟线程"));
    }

    @Test
    public void registeredComponentsAreListedWithTheirThreadCounts() {
        List<String> lines = ThreadUsageTracker.summaryLines(
                records("sessionScheduler", "1", "requestExecutor", "4"), 64);

        List<String> componentLines = new ArrayList<>();
        for (String line : lines) {
            if (line.contains(" = ")) {
                componentLines.add(line);
            }
        }
        assertEquals("每个登记项必须各占一行（否则运维数不出规模）：" + lines, 2, componentLines.size());
        assertTrue("必须带上组件名与线程数：" + componentLines.get(0),
                componentLines.get(0).contains("sessionScheduler") && componentLines.get(0).contains("1"));
        assertTrue("必须带上组件名与线程数：" + componentLines.get(1),
                componentLines.get(1).contains("requestExecutor") && componentLines.get(1).contains("4"));
    }

    @Test
    public void platformThreadTotalIsPrinted() {
        List<String> lines = ThreadUsageTracker.summaryLines(Collections.emptyList(), 42);
        assertTrue("必须打出 JVM 平台线程总数（运维据此判断规模）：" + lines.get(0),
                lines.get(0).contains("42"));
    }

    @Test
    public void unreadableTotalIsNotPrintedAsZero() {
        List<String> lines = ThreadUsageTracker.summaryLines(Collections.emptyList(), -1);
        String first = lines.get(0);
        assertTrue("读不到平台线程数时必须写「读不到」：" + first, first.contains("读不到"));
        assertTrue("读不到时不能打出一个会被当成真实值的 0：" + first, !first.contains("平台线程 0 个"));
    }

    @Test
    public void emptyRegistryStillExplainsTheMetric() {
        List<String> lines = ThreadUsageTracker.summaryLines(Collections.emptyList(), 10);

        assertEquals("空表也要有首尾两行（口径声明 + 指路）：" + lines, 2, lines.size());
        assertTrue("没有登记项时也必须声明口径：" + lines.get(0), lines.get(0).contains("不是并发上限"));
        assertTrue("没有登记项时也必须指路：" + lines.get(1), lines.get(1).contains("ActorRuntimeMonitor"));
    }

    @Test
    public void platformThreadCountIsReadable() {
        int count = ThreadUsageTracker.currentPlatformThreadCount();
        assertTrue("在正常 JVM 上必须能读到平台线程数（当前至少要有主线程）：" + count, count > 0);
    }

    private static List<ThreadUsageTracker.ThreadUseRecord> records(String... namesAndCounts) {
        List<ThreadUsageTracker.ThreadUseRecord> records = new ArrayList<>();
        for (int i = 0; i + 1 < namesAndCounts.length; i += 2) {
            records.add(new ThreadUsageTracker.ThreadUseRecord(namesAndCounts[i],
                    Integer.parseInt(namesAndCounts[i + 1])));
        }
        return records;
    }
}
