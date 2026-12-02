package com.zyd.game.misc.mail.retention;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;

/**
 * {@link MailRetentionArchive} 的落盘格式：表头、转义、追加与行数。
 *
 * <p>归档是删除前唯一的证据，所以这里断言的是<b>能被再次读懂</b>：
 * 标题/正文里的制表符与换行必须转义，否则一行会被拆成两行，恢复时列会错位。
 */
public class MailRetentionArchiveTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final long T0 = 1_700_000_000_000L;

    @Test
    public void writesHeaderThenEscapedRowsAndFlushesEachBatch() throws IOException {
        Path dir = temp.newFolder("archive").toPath();
        try (MailRetentionArchive archive = MailRetentionArchive.open(dir, T0)) {
            archive.appendAll(List.of(mail(1L, "标题\t带制表符", "正文\n换行与\\反斜杠")));
            assertEquals(1, archive.rows());
            // 第一批写完后文件就应可读（不必等 close）：崩溃时靠的就是这一点。
            List<String> afterFirst = Files.readAllLines(archive.path(), StandardCharsets.UTF_8);
            assertEquals("表头 + 1 行", 2, afterFirst.size());

            archive.appendAll(List.of(mail(2L, "第二封", "普通正文")));
            assertEquals(2, archive.rows());

            List<String> lines = Files.readAllLines(archive.path(), StandardCharsets.UTF_8);
            assertEquals(MailRetentionArchive.HEADER, lines.get(0));
            assertEquals("表头 + 2 行", 3, lines.size());
            assertTrue("制表符要转义，否则一行会被拆成两行：" + lines.get(1), lines.get(1).contains("\\t"));
            assertTrue("换行要转义：" + lines.get(1), lines.get(1).contains("\\n"));
            assertTrue("反斜杠要转义：" + lines.get(1), lines.get(1).contains("\\\\"));
            assertTrue("第二封也要在：" + lines.get(2), lines.get(2).contains("第二封"));
        }
    }

    @Test
    public void secondArchiveInTheSameSecondGetsItsOwnFile() throws IOException {
        Path dir = temp.newFolder("twice").toPath();
        try (MailRetentionArchive first = MailRetentionArchive.open(dir, T0)) {
            first.appendAll(List.of(mail(1L, "a", "")));
        }
        try (MailRetentionArchive second = MailRetentionArchive.open(dir, T0)) {
            second.appendAll(List.of(mail(2L, "b", "")));
        }

        assertTrue("两个文件不能互相覆盖", !firstPath(dir).equals(secondPath(dir)));
        try (var stream = Files.list(dir)) {
            assertEquals(2, stream.count());
        }
    }

    @Test
    public void escapeLeavesOrdinaryTextAlone() {
        assertEquals("普通文本 123", MailRetentionArchive.escape("普通文本 123"));
        assertEquals("", MailRetentionArchive.escape(null));
    }

    private static Path firstPath(Path dir) throws IOException {
        try (var stream = Files.list(dir)) {
            return stream.sorted().findFirst().orElseThrow();
        }
    }

    private static Path secondPath(Path dir) throws IOException {
        try (var stream = Files.list(dir)) {
            return stream.sorted().skip(1).findFirst().orElseThrow();
        }
    }

    private static Mail mail(long id, String title, String body) {
        MailDraft draft = new MailDraft(7001L, MailType.COMPENSATION, title, body,
                List.of(new MailAttachment("currency", 1, 10)), "ops", "GM_GRANT", T0, T0 + 30L * 86_400_000L);
        return draft.withId(id);
    }
}
