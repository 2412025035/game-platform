package com.zyd.game.windowbench;

import org.junit.Test;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 运行留底的回归：目录里必须是"约定里写的那套文件"，且记录完要把 stdout/stderr 还回去。
 * <p>
 * 两条都来自实际踩到的坑：
 * <ul>
 *   <li>{@code steps.tsv} 过去是首次 {@code recordStep} 才惰性创建的，于是模式 1/2 的运行目录里
 *       <b>没有这个文件</b>，而 {@code meta.txt} 末尾却列着它 —— 看的人无法区分
 *       "这一步没有流程事件"和"文件根本没生成"；</li>
 *   <li>{@code close()} 过去把 {@code System.out} 设回 tee（往已关闭的文件写）、
 *       把 {@code System.err} 设成旧的 {@code System.out}，捕获的真 stderr 从未使用。</li>
 * </ul>
 */
public class RunRecorderTest {

    @Test
    public void runDirectoryMustContainEveryConventionFile() throws Exception {
        PrintStream realOut = System.out;
        PrintStream realErr = System.err;
        Path root = Files.createTempDirectory("wb-recorder");
        Path dir;
        try {
            try (RunRecorder recorder = RunRecorder.start(
                    "unittest-recorder", root, new String[]{"--io=10"}, List.of("banner=unit"))) {
                dir = recorder.directory();

                // 1) start 之后：四个文件必须已经在（conclusion 例外）
                assertTrue("meta.txt 必须存在", Files.isRegularFile(dir.resolve("meta.txt")));
                assertTrue("report.txt 必须存在", Files.isRegularFile(dir.resolve("report.txt")));
                assertTrue("results.tsv 必须在 start 时就建出（而不是等第一条测量）",
                        Files.isRegularFile(dir.resolve("results.tsv")));
                assertTrue("steps.tsv 必须存在 —— 惰性创建会让模式 1/2 的目录缺这个文件",
                        Files.isRegularFile(dir.resolve("steps.tsv")));
                assertFalse("还没写结论，就不该有 conclusion.txt",
                        Files.exists(dir.resolve("conclusion.txt")));

                // 2) 表必须带表头，否则"文件存在"没有意义
                assertTrue("results.tsv 首行应是表头: "
                                + Files.readString(dir.resolve("results.tsv")),
                        Files.readString(dir.resolve("results.tsv")).startsWith("timestamp"));
                assertTrue("steps.tsv 首行应是表头: " + Files.readString(dir.resolve("steps.tsv")),
                        Files.readString(dir.resolve("steps.tsv")).startsWith("时间"));

                // 3) 记录一次测量、一个流程事件、一份结论
                recorder.record(sampleResult(), "unittest", "GLOBAL", "内置模拟负载");
                recorder.recordStep("phase", "阶段一", null, Map.of("k", "v"));
                recorder.recordText("详细结果", "峰值在线 30 / 30");
                recorder.writeConclusion("结论正文", List.of("前提一"));
            }

            // 4) 留底内容落盘正确：表头 + 1 行数据
            List<String> rows = Files.readAllLines(dir.resolve("results.tsv"));
            assertEquals("results.tsv = 表头 + 1 行: " + rows, 2, rows.size());
            assertTrue("数据行要带 command 列: " + rows.get(1), rows.get(1).contains("unittest-recorder"));
            // 列数必须与表头一致：加/删列时最容易漏改一处，导致整张表错位
            assertEquals("results.tsv 数据行列数必须等于表头列数",
                    rows.get(0).split("\t", -1).length, rows.get(1).split("\t", -1).length);
            assertTrue("必须有 profile 列（跨运行才知道这行测的是哪个档位）: " + rows.get(0),
                    rows.get(0).contains("profile"));
            assertTrue("必须有 adapter 列（区分真实适配器与内置模拟负载）: " + rows.get(0),
                    rows.get(0).contains("adapter"));
            assertTrue("profile 值要写进去: " + rows.get(1), rows.get(1).contains("GLOBAL"));

            List<String> steps = Files.readAllLines(dir.resolve("steps.tsv"));
            assertEquals("steps.tsv = 表头 + 1 行: " + steps, 2, steps.size());
            assertTrue(steps.get(1).contains("阶段一"));

            assertTrue("conclusion.txt 必须写到第二段（适用前提）: "
                            + Files.readString(dir.resolve("conclusion.txt")),
                    Files.readString(dir.resolve("conclusion.txt")).contains("## 适用前提与已知局限"));

            // 5) 跨运行汇总表：表头 + 1 行，且列数与 per-run 表一致（约定里写的是"同构累积"）
            List<String> history = Files.readAllLines(root.resolve("history.tsv"));
            assertTrue("history.tsv 要有表头: " + history, history.get(0).startsWith("timestamp"));
            assertEquals("history.tsv 要有表头 + 本轮数据行: " + history, 2, history.size());
            assertEquals("history 与 results 必须同构（列数相同）",
                    rows.get(0).split("\t", -1).length, history.get(0).split("\t", -1).length);
            assertTrue("history.tsv 要有本轮的数据行: " + history, history.get(1).contains("unittest-recorder"));

            // 6) HTML 报告：收尾时生成，内容必须取自同一份记录（不是重新解析文本）
            assertTrue("close() 必须写出 report.html（它是给人看的那份报告）",
                    Files.isRegularFile(dir.resolve("report.html")));
            String html = Files.readString(dir.resolve("report.html"));
            assertTrue("HTML 要带上测量值: " + html.length(), html.contains("50000.0"));
            assertTrue("HTML 要带上这一步的标签（对回场景中的哪一步）", html.contains("unittest"));
            assertTrue("HTML 要带上文本块", html.contains("峰值在线 30 / 30"));
            assertTrue("HTML 要带上结论", html.contains("结论正文"));
            assertTrue("HTML 要带上适用前提（数字脱离前提会被误用）", html.contains("前提一"));
            assertTrue("HTML 要带指标词典（每个指标的含义要在报告里）", html.contains("指标词典"));
            assertTrue("HTML 要带跨运行趋势（本轮的行已在 history.tsv 里）", html.contains("跨运行趋势"));
            assertTrue("HTML 要记录日志设施状态（判断日志是否会丢行的唯一线索）",
                    Files.readString(dir.resolve("meta.txt")).contains("日志框架"));
        } finally {
            deleteRecursively(root);
        }

        // 6) 恢复 stdout/stderr：必须还原成开始前那两个真流
        assertSame("close() 必须把 System.out 还原成真正的控制台流", realOut, System.out);
        assertSame("close() 必须把 System.err 还原成真正的控制台流", realErr, System.err);
    }

    /**
     * 每轮的表也要带表头：{@code recordRow} 写的是"一次运行内的表"，
     * 没有表头就得回头翻代码才知道列含义。
     */
    @Test
    public void perRunTableAlsoGetsItsHeader() throws Exception {
        Path root = Files.createTempDirectory("wb-recorder-row");
        try {
            Path dir;
            try (RunRecorder recorder = RunRecorder.start(
                    "unittest-row", root, new String[]{"--players=1"}, List.of())) {
                dir = recorder.directory();
                recorder.recordRow("fleet", "玩家数\t吞吐", "1\t100");
                recorder.recordRow("fleet", "玩家数\t吞吐", "2\t200");
            }
            List<String> rows = Files.readAllLines(dir.resolve("fleet.tsv"));
            assertEquals("表头只能写一次: " + rows, 3, rows.size());
            assertEquals("玩家数\t吞吐", rows.get(0));
            assertEquals("1\t100", rows.get(1));
            assertEquals("2\t200", rows.get(2));
        } finally {
            deleteRecursively(root);
        }
    }

    private static BenchResult sampleResult() {
        return new BenchResult(
                64, 256, 50000, 50000, 50000, 0, false,
                1000.0d, 50000.0d,
                101L, 909L, 7L, 77L, 5L, 55L, 555L,
                64, 17.8d, 256, true, "GLOBAL running=64");
    }

    private static void deleteRecursively(Path root) {
        try (var paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (java.io.IOException ignored) {
                    // 临时目录清理失败不影响用例结论。
                }
            });
        } catch (java.io.IOException ignored) {
            // 同上。
        }
    }
}
