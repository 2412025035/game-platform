package com.zyd.game.config.export;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link ParamPublishMain} 的用例：命令行的三条行为 —— 报告里要有遮蔽、没有上一份快照要说清前提、
 * 没有变化时不落盘。
 *
 * <p>这些结论都必须从<b>进程出口</b>（stdout / 文件 / 退出码）观察，不能只测内部对象：
 * 报告是给运维看的，它长得对不对只有出口能证明。
 */
public class ParamPublishMainTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    private int run(String... args) {
        PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);
        return ParamPublishMain.run(args, out, err);
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    private Path write(String name, String... lines) throws IOException {
        Path file = folder.newFile(name).toPath();
        Files.writeString(file, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        return file;
    }

    @Test
    public void writesSqlAndPrintsMaskedReport() throws IOException {
        Path current = write("params.jsonl",
                "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":\"200\"}");
        Path previous = write("previous.jsonl",
                "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":\"100\"}");
        Path overrides = write("overrides.jsonl",
                "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":\"180\","
                        + "\"operator\":\"张三\",\"reason\":\"工单 A-1\",\"expireAtMs\":1795852800000}");
        Path sql = folder.getRoot().toPath().resolve("out/param-publish.sql");

        int code = run("--env=dev", "--version=12", "--current=" + current,
                "--previous=" + previous, "--overrides=" + overrides,
                "--now=1795766400000", "--zone=Asia/Shanghai", "--out=" + sql);

        assertEquals(err(), 0, code);
        assertTrue("报告里要有遮蔽行：" + out(), out().contains("被 override 遮蔽"));
        assertTrue("报告要给出操作员：" + out(), out().contains("张三"));
        assertTrue("SQL 必须落盘", Files.isRegularFile(sql));
        String text = Files.readString(sql, StandardCharsets.UTF_8);
        assertTrue(text, text.contains("INSERT INTO `config_param`"));
        // 只看语句行：文件头注释会（有意地）提到覆盖表名，提醒评审「这里没有它」。
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--")) {
                continue;
            }
            assertFalse("导出侧不许写覆盖表：" + trimmed, trimmed.contains("config_override"));
        }
    }

    @Test
    public void missingPreviousIsCalledOut() throws IOException {
        Path current = write("params.jsonl",
                "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":\"200\"}");

        int code = run("--env=dev", "--version=1", "--current=" + current);

        assertEquals(err(), 0, code);
        assertTrue("没有上一份快照时必须说清「全部按新增统计」这个前提：" + out(),
                out().contains("全部按「新增」统计"));
        assertTrue("没给 --out 时把 SQL 打到报告里", out().contains("INSERT INTO `config_param`"));
    }

    @Test
    public void noChangesDoesNotWriteFile() throws IOException {
        Path current = write("params.jsonl",
                "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":\"100\"}");
        Path previous = write("previous.jsonl",
                "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":\"100\"}");
        Path sql = folder.getRoot().toPath().resolve("out/param-publish.sql");

        int code = run("--env=dev", "--version=2", "--current=" + current,
                "--previous=" + previous, "--out=" + sql);

        assertEquals(err(), 0, code);
        assertTrue(out(), out().contains("没有变化，未生成 SQL"));
        assertFalse("没有变化就不该留下一个空脚本", Files.exists(sql));
    }

    @Test
    public void badJsonLineReportsLineNumber() throws IOException {
        Path current = write("params.jsonl",
                "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":\"200\"}",
                "{\"table\":\"activity\",\"key\":");
        Path sql = folder.getRoot().toPath().resolve("out/param-publish.sql");

        int code = run("--env=dev", "--version=1", "--current=" + current, "--out=" + sql);

        assertEquals("坏文件必须是退出码 2", 2, code);
        assertTrue("错误消息必须带行号（否则几百行里定位一次要几分钟）：" + err(),
                err().contains("第 2 行"));
    }

    @Test
    public void missingRequiredOptionIsRejected() throws IOException {
        int code = run("--env=dev", "--current=whatever.jsonl");

        assertEquals(2, code);
        assertTrue(err(), err().contains("缺参数 --version"));
    }
}
