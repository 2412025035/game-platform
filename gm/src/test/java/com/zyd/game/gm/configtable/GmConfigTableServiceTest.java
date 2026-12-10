package com.zyd.game.gm.configtable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;

import com.zyd.game.config.runtime.ConfigManifest;
import com.zyd.game.config.runtime.ConfigTableException;

/**
 * <b>GM 收件口</b>：完整快照能入库、坏快照被拒、zip 越界被拒、超限被拒、能列出已入库的。
 *
 * <p>这些断言对应四类真实事故：
 * <ul>
 *   <li>传了一份缺文件的 zip —— 游戏服装载时才炸，而那时人已经在等「生效」；</li>
 *   <li>产物被改过一个字节 —— 只有哈希能发现；</li>
 *   <li>zip 里带 {@code ../} —— 会把文件写到上传目录之外；</li>
 *   <li>「传上去了」但没人知道怎么让它生效 —— 应答必须带执行命令。</li>
 * </ul>
 */
public class GmConfigTableServiceTest {

    @Test
    public void storesValidSnapshotFromFiles() throws IOException {
        Path product = snapshotDir();
        GmConfigTableService service = service(Files.createTempDirectory("gm-ct-"), 1024 * 1024);

        GmConfigTableView view = service.store("dev-1207", uploads(product));

        assertEquals(12, view.snapshotId().length());
        assertEquals(2, view.tables().size());
        assertTrue(view.applyCommand().startsWith("reload_tables "),
                "应答必须给出在目标服执行的命令：" + view.applyCommand());
        assertTrue(view.applyCommand().endsWith(" persist"));
        assertTrue(Files.isRegularFile(Path.of(view.dir()).resolve("manifest.jsonl")),
                "快照要真的落盘：" + view.dir());
    }

    @Test
    public void scopeNoteNamesTheTablesAndTheLoadModeBoundary() throws IOException {
        // 2026-12-10：热更边界必须随应答回给页面。上线初期只有清单里的表能热更，
        // 而且只对 configSource=db 的进程生效 —— 不说清这件事，操作员会把
        // 「上传成功」读成「所有策划配置都热更了」。
        Path product = snapshotDir();
        GmConfigTableService service = service(Files.createTempDirectory("gm-ct-"), 1024 * 1024);

        GmConfigTableView view = service.store("scope", uploads(product));

        String note = view.scopeNote();
        for (GmConfigTableView.TableEntry entry : view.tables()) {
            assertTrue(note.contains(entry.table()),
                    "边界文本要列出这次涉及哪些表（" + entry.table() + "）：" + note);
        }
        assertTrue(note.contains("其余策划配置"), "要说清「其余表还没纳入产物、改它们要发版」：" + note);
        assertTrue(note.contains("configSource=db"), "要说清「只对按库加载的进程生效」：" + note);
        assertTrue(note.contains("reload_tables"), "要给出文件模式进程的处置方式：" + note);
    }

    @Test
    public void rejectsUploadWithoutManifest() throws IOException {
        GmConfigTableService service = service(Files.createTempDirectory("gm-ct-"), 1024 * 1024);
        List<GmConfigTableService.UploadedFile> files = List.of(new GmConfigTableService.UploadedFile(
                "item_tbcurrency.json", "[]".getBytes(StandardCharsets.UTF_8)));
        try {
            service.store("no-manifest", files);
            fail("没有 manifest.jsonl 必须被拒绝");
        } catch (ConfigTableException e) {
            assertTrue(e.getMessage().contains("清单不存在"), e.getMessage());
        }
    }

    @Test
    public void rejectsTamperedFile() throws IOException {
        Path product = snapshotDir();
        List<GmConfigTableService.UploadedFile> files = new ArrayList<>(uploads(product));
        for (int i = 0; i < files.size(); i++) {
            if (files.get(i).fileName().equals("item_tbstuff.json")) {
                files.set(i, new GmConfigTableService.UploadedFile(
                        "item_tbstuff.json", "[]".getBytes(StandardCharsets.UTF_8)));
            }
        }
        GmConfigTableService service = service(Files.createTempDirectory("gm-ct-"), 1024 * 1024);
        try {
            service.store("tampered", files);
            fail("内容被改过必须被拒绝");
        } catch (ConfigTableException e) {
            assertTrue(e.getMessage().contains("哈希不符") || e.getMessage().contains("字节数不符"),
                    e.getMessage());
        }
    }

    @Test
    public void rejectsZipTraversal() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("../../escaped.txt"));
            zip.write("x".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        GmConfigTableService service = service(Files.createTempDirectory("gm-ct-"), 1024 * 1024);
        try {
            service.store("evil", List.of(new GmConfigTableService.UploadedFile(
                    "evil.zip", bytes.toByteArray())));
            fail("zip 里的 ../ 必须被拒绝");
        } catch (ConfigTableException e) {
            assertTrue(e.getMessage().contains("越界路径"), e.getMessage());
        }
    }

    @Test
    public void rejectsTooLargeUpload() throws IOException {
        Path product = snapshotDir();
        GmConfigTableService service = service(Files.createTempDirectory("gm-ct-"), 8);
        try {
            service.store("big", uploads(product));
            fail("超过上限必须被拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("过大"), e.getMessage());
        }
    }

    @Test
    public void listsStoredSnapshots() throws IOException {
        Path root = Files.createTempDirectory("gm-ct-");
        GmConfigTableService service = service(root, 1024 * 1024);
        service.store("first", uploads(snapshotDir()));

        List<GmConfigTableView> views = service.list();
        assertEquals(1, views.size());
        assertFalse(views.get(0).tables().isEmpty());
    }

    // ------------------------------------------------------------------ 样例

    private static GmConfigTableService service(Path dir, long maxBytes) {
        return new GmConfigTableService(dir.toString(), maxBytes);
    }

    /** 造一份合法的两表快照（与真实产物同名同结构）。 */
    private static Path snapshotDir() throws IOException {
        Path dir = Files.createTempDirectory("snapshot-");
        byte[] currency = "[{\"id\":1}]".getBytes(StandardCharsets.UTF_8);
        byte[] stuff = "[{\"id\":2}]".getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("item_tbcurrency.json"), currency);
        Files.write(dir.resolve("item_tbstuff.json"), stuff);
        ConfigManifest.write(dir, List.of(
                new ConfigManifest.Entry("currency", "item_tbcurrency.json",
                        ConfigManifest.sha256Hex(currency), currency.length),
                new ConfigManifest.Entry("stuff", "item_tbstuff.json",
                        ConfigManifest.sha256Hex(stuff), stuff.length)));
        return dir;
    }

    private static List<GmConfigTableService.UploadedFile> uploads(Path dir) throws IOException {
        List<GmConfigTableService.UploadedFile> files = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            for (Path file : stream.sorted().toList()) {
                files.add(new GmConfigTableService.UploadedFile(
                        file.getFileName().toString(), Files.readAllBytes(file)));
            }
        }
        return files;
    }
}
