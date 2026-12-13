package com.zyd.game.gameserver.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.TreeMap;

import org.junit.Test;

/**
 * {@code print_info} 的计数段格式（{@link AdminHandler_PrintInfo#appendCounters}）。
 *
 * <h2>为什么单独测这一段</h2>
 * 整条 {@code print_info} 在单测里起不来：正文里有引擎统计（{@code AdminSupport}）与在线用户数
 * （{@code UserService} 是进程单例，类初始化就去读 {@code ServerEngine} 配置，未初始化直接 NPE）。
 * 而这一段恰恰是**唯一会因数据形状变化而读错**的地方 —— 序列名里带 {@code |}、值可能是 0、
 * 丢弃计数只在异常时出现。
 *
 * <p>判据：每行形如 {@code counters.<键路径>:<值>}，第一行是 {@code counters.seriesCount:N}；
 * {@code counters.dropped} 只在大于 0 时出现（常驻 0 会让运维习惯性忽略它）。
 */
public class AdminHandler_PrintInfoTest {

    @Test
    public void emptyCountersPrintSeriesCountZeroAndNoDroppedLine() {
        StringBuilder sb = new StringBuilder();
        AdminHandler_PrintInfo.appendCounters(sb, new TreeMap<String, Long>(), 0L);

        assertEquals("counters.seriesCount:0\n", sb.toString());
    }

    @Test
    public void eachSeriesGetsItsOwnLineInMapOrder() {
        Map<String, Long> counters = new TreeMap<String, Long>();
        counters.put("SchedulerStatus|main|DailyJob|SubmitTaskNum", 3L);
        counters.put("SchedulerStatus|main|DailyJob|RunningTaskCostTimeNS", 0L);

        StringBuilder sb = new StringBuilder();
        AdminHandler_PrintInfo.appendCounters(sb, counters, 0L);

        String text = sb.toString();
        assertTrue("必须报序列数（0 与「没接通」要能分开）：" + text, text.startsWith("counters.seriesCount:2\n"));
        assertTrue("每个序列一行，键路径原样保留（| 是层级分隔符）：" + text,
                text.contains("counters.SchedulerStatus|main|DailyJob|SubmitTaskNum:3\n"));
        assertTrue("值为 0 也要打印（0 是读数，不是「没有」）：" + text,
                text.contains("counters.SchedulerStatus|main|DailyJob|RunningTaskCostTimeNS:0\n"));
        assertFalse("没丢弃过就不要出现 dropped 行", text.contains("counters.dropped"));
    }

    @Test
    public void droppedLineAppearsOnlyWhenPositive() {
        StringBuilder sb = new StringBuilder();
        AdminHandler_PrintInfo.appendCounters(sb, new TreeMap<String, Long>(), 7L);

        assertTrue("丢弃过就必须可见（超上限或键非法）：" + sb, sb.toString().contains("counters.dropped:7\n"));
    }

    @Test
    public void rpcCountersPrintOwnSeriesCountAndKeepKeyPath() {
        Map<String, Long> rpc = new TreeMap<String, Long>();
        rpc.put("Rpc|Call|zyd.rpc.warzone.v1.WarZoneQueryService/GetWarZoneSnapshot", 4L);
        rpc.put("Rpc|CallFailed|zyd.rpc.warzone.v1.WarZoneQueryService/GetWarZoneSnapshot|DEADLINE_EXCEEDED", 2L);

        StringBuilder sb = new StringBuilder();
        AdminHandler_PrintInfo.appendRpcCounters(sb, rpc);

        String text = sb.toString();
        assertTrue("与 counters.* 分开报，首行是序列数：" + text, text.startsWith("rpc.seriesCount:2\n"));
        assertTrue("调用数原样保留键路径：" + text,
                text.contains("rpc.Rpc|Call|zyd.rpc.warzone.v1.WarZoneQueryService/GetWarZoneSnapshot:4\n"));
        assertTrue("失败必须带状态码分片：" + text,
                text.contains("rpc.Rpc|CallFailed|zyd.rpc.warzone.v1.WarZoneQueryService/GetWarZoneSnapshot"
                        + "|DEADLINE_EXCEEDED:2\n"));
    }
}
