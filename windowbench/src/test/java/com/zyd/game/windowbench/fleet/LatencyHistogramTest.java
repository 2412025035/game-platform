package com.zyd.game.windowbench.fleet;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 延迟直方图的回归。
 * <p>
 * 这是<b>测量仪器</b>，不是业务逻辑。仪器不准的话，后面所有"承载量"的结论都是错的，
 * 而且错得没有痕迹 —— 报告上照样是一个好看的百分位数。所以这里的断言全部是
 * 可手算验证的具体数值，并且专门覆盖两类最容易写错的地方：
 * <ol>
 *   <li><b>桶边界</b>：值落在哪个桶、桶的上界是多少，两者必须自洽，
 *       且上界<b>绝不能小于真实值</b>（低估延迟会让容量规划偏乐观）；</li>
 *   <li><b>合并</b>：各玩家私有直方图合并之后，分位数必须与"把样本放在一起"一致。</li>
 * </ol>
 */
public class LatencyHistogramTest {

    /**
     * 小值必须<b>逐个精确</b>记录，不能有桶误差。
     */
    @Test
    public void shouldRecordSmallValuesExactly() {
        LatencyHistogram histogram = new LatencyHistogram();
        for (int i = 1; i <= 100; i++) {
            histogram.record(i);
        }
        assertEquals(100, histogram.count());
        assertEquals("p50 应精确等于 50", 50, histogram.percentileMicros(0.50));
        assertEquals("p99 应精确等于 99", 99, histogram.percentileMicros(0.99));
        assertEquals("p100 应精确等于 100", 100, histogram.percentileMicros(1.0));
        assertEquals(100, histogram.maxMicros());
        assertEquals(50.5, histogram.meanMicros(), 1e-9);
    }

    /**
     * 全 0 也必须工作（本机回环下延迟可能真的量到 0 微秒）。
     */
    @Test
    public void shouldHandleZeroLatency() {
        LatencyHistogram histogram = new LatencyHistogram();
        for (int i = 0; i < 10; i++) {
            histogram.record(0);
        }
        assertEquals(10, histogram.count());
        assertEquals(0, histogram.percentileMicros(0.99));
        assertEquals(0, histogram.maxMicros());
        assertEquals(0.0, histogram.meanMicros(), 1e-9);
    }

    /**
     * 空直方图不能抛异常（压测可能因为全部登录失败而没有任何业务样本）。
     */
    @Test
    public void shouldReturnZeroForEmptyHistogram() {
        LatencyHistogram histogram = new LatencyHistogram();
        assertEquals(0, histogram.count());
        assertEquals(0, histogram.percentileMicros(0.5));
        assertEquals(0, histogram.percentileMicros(1.0));
        assertEquals(0, histogram.maxMicros());
        assertEquals(0.0, histogram.meanMicros(), 1e-9);
    }

    /**
     * 桶的<b>上界绝不能小于真实值</b>。低估延迟会让容量规划偏乐观，是最危险的错误方向。
     * 同时上界也不该离真实值太远：误差上界是 1/16（6.25%），加 1 是为了覆盖整除的边界。
     */
    @Test
    public void bucketUpperBoundsMustNeverUnderestimate() {
        long[] samples = {
                0, 1, 2, 127, 128, 255, 256, 257, 300, 511, 512, 513,
                1023, 1024, 4095, 4096, 65535, 65536,
                1_000_000, 10_000_000, 60_000_000, 1_000_000_000L
        };
        for (long value : samples) {
            int index = LatencyHistogram.indexOf(value);
            assertTrue("下标必须落在表内: value=" + value + " index=" + index,
                    index >= 0 && index < LatencyHistogram.bucketCount());
            long upper = LatencyHistogram.upperBoundMicros(index);
            assertTrue("上界不能小于真实值: value=" + value + " upper=" + upper, upper >= value);
            long tolerance = Math.max(2, value / 16 + 1);
            assertTrue("上界不能离真实值太远: value=" + value + " upper=" + upper,
                    upper <= value + tolerance);
        }
    }

    /**
     * 桶边界必须<b>自洽</b>：一个桶的上界，必须还落在同一个桶里；下一个值必须落到下一个桶。
     * <p>
     * 这条能一次性抓出"分桶公式和上界公式用了不同口径"这类错误 ——
     * 那种错误的表现是分位数偶尔偏小，肉眼几乎看不出来。
     */
    @Test
    public void bucketBoundariesMustBeSelfConsistent() {
        for (int index = 0; index < LatencyHistogram.bucketCount(); index++) {
            long upper = LatencyHistogram.upperBoundMicros(index);
            assertEquals("上界自身必须属于同一个桶: index=" + index + " upper=" + upper,
                    index, LatencyHistogram.indexOf(upper));
            // 最后一个桶的上界就是 Long.MAX_VALUE，+1 会溢出，必须跳过
            if (upper < Long.MAX_VALUE - 1) {
                assertEquals("上界 +1 必须属于下一个桶: index=" + index,
                        index + 1, LatencyHistogram.indexOf(upper + 1));
            }
        }
    }

    /**
     * 负值必须被当成 0，而不是算出越界下标（越界下标会污染别的桶，把分位数搞乱）。
     */
    @Test
    public void negativeValuesMustBeTreatedAsZero() {
        LatencyHistogram histogram = new LatencyHistogram();
        histogram.record(-1);
        histogram.record(Long.MIN_VALUE);
        assertEquals(2, histogram.count());
        assertEquals(0, histogram.maxMicros());
        assertEquals(0, histogram.percentileMicros(0.99));
        assertEquals("负数不能污染别的桶",
                0, histogram.percentileMicros(1.0));
    }

    /**
     * 合并两条玩家直方图之后，分位数必须等于"把所有样本一起算"的结果。
     * <p>
     * 舰队就是这么算总延迟的（每个玩家私有直方图，结束再合并），所以这条错了，
     * 报告上的 p95/p99 就没有意义。
     */
    @Test
    public void mergeMustEqualCombinedSamples() {
        LatencyHistogram left = new LatencyHistogram();
        LatencyHistogram right = new LatencyHistogram();
        for (int i = 1; i <= 100; i++) {
            left.record(i);
            right.record(i + 1000);      // 右侧样本更大，必须影响分位数
        }

        LatencyHistogram combined = new LatencyHistogram();
        for (int i = 1; i <= 100; i++) {
            combined.record(i);
            combined.record(i + 1000);
        }

        left.merge(right);
        assertEquals("合并后样本数", combined.count(), left.count());
        for (double p : new double[]{0.0, 0.10, 0.25, 0.50, 0.75, 0.90, 0.95, 0.99, 1.0}) {
            assertEquals("p=" + p + " 必须一致",
                    combined.percentileMicros(p), left.percentileMicros(p));
        }
        assertEquals("最大值必须一致", combined.maxMicros(), left.maxMicros());
        assertEquals("平均值必须一致", combined.meanMicros(), left.meanMicros(), 1e-9);
    }

    /**
     * 合并空直方图不能改变任何东西（某些玩家可能一个样本都没有）。
     */
    @Test
    public void mergeEmptyHistogramIsNoOp() {
        LatencyHistogram histogram = new LatencyHistogram();
        histogram.record(42);
        long before = histogram.percentileMicros(0.5);
        histogram.merge(new LatencyHistogram());
        histogram.merge(null);
        assertEquals(1, histogram.count());
        assertEquals(before, histogram.percentileMicros(0.5));
    }

    /**
     * 分位数必须在 0.0~1.0 之间被夹住：传 1.5 或 -0.5 不该抛异常，
     * 更不该返回一个越界的结果。
     */
    @Test
    public void percentileInputMustBeClamped() {
        LatencyHistogram histogram = new LatencyHistogram();
        for (int i = 1; i <= 50; i++) {
            histogram.record(i);
        }
        assertEquals("超范围应按 1.0 处理", 50, histogram.percentileMicros(1.5));
        assertEquals("负值应按 0.0 处理", 1, histogram.percentileMicros(-0.5));
    }

    /**
     * reset 之后必须完全回到初始状态（多轮复用同一个直方图时用）。
     */
    @Test
    public void resetMustClearEverything() {
        LatencyHistogram histogram = new LatencyHistogram();
        for (int i = 1; i <= 100; i++) {
            histogram.record(i * 10);
        }
        histogram.reset();
        assertEquals(0, histogram.count());
        assertEquals(0, histogram.maxMicros());
        assertEquals(0.0, histogram.meanMicros(), 1e-9);
        assertEquals(0, histogram.percentileMicros(0.99));

        histogram.record(7);
        assertEquals("reset 之后必须还能继续用", 7, histogram.percentileMicros(0.99));
    }

    /**
     * 分位数在大样本下必须落在合理的桶里（相对误差 ≤ 6.25%）。
     * <p>
     * 这里<b>不</b>断言"精确等于真值"：桶是对数的，会向上取到桶的上界。
     * 断言的是两件事：不小于真值（绝不低估延迟），且误差在文档承诺的范围内。
     */
    @Test
    public void percentileShouldStayWithinDocumentedError() {
        LatencyHistogram histogram = new LatencyHistogram();
        for (int i = 1; i <= 1000; i++) {
            histogram.record(i);
        }
        assertEquals("精确区间的分位数必须精确", 50, histogram.percentileMicros(0.05));

        long p99 = histogram.percentileMicros(0.99);
        assertTrue("p99 不能小于真值 990，实际 " + p99, p99 >= 990);
        assertTrue("p99 的桶误差不能超过 6.25%，实际 " + p99, p99 <= 990 + 990 / 16 + 1);

        long p90 = histogram.percentileMicros(0.90);
        assertTrue("p90 不能小于真值 900，实际 " + p90, p90 >= 900);
        assertTrue("p90 的桶误差不能超过 6.25%，实际 " + p90, p90 <= 900 + 900 / 16 + 1);
    }

    /**
     * 分位数不得超过精确记录的最大值。
     * <p>
     * 反例（本用例就是为它写的）：99 个 1000µs + 1 个 1050µs，最大值落在上界 1151µs 的桶里，
     * 于是 p99 返回 1151 &gt; 1050 —— 报告里"p99 比最大还大"，读者只会认为分位数算错了。
     * 它还让 {@code PlayerFleetTest} 偶发失败（断言 {@code p99 ≤ 最大}），取决于样本落点。
     * 夹取不会低估：真分位数必然 ≤ 最大值。
     */
    @Test
    public void percentileMustNotExceedExactMax() {
        LatencyHistogram histogram = new LatencyHistogram();
        for (int i = 0; i < 99; i++) {
            histogram.record(1000);
        }
        histogram.record(1050);
        assertEquals("最大值必须精确记录", 1050, histogram.maxMicros());

        for (double percentile : new double[]{0.5, 0.9, 0.99, 1.0}) {
            long value = histogram.percentileMicros(percentile);
            assertTrue("p" + percentile + " = " + value + " 不得超过最大值 " + histogram.maxMicros(),
                    value <= histogram.maxMicros());
        }
        assertEquals("p100 应当就是最大值", 1050, histogram.percentileMicros(1.0));
    }
}
