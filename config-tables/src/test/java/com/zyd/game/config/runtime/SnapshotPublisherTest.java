package com.zyd.game.config.runtime;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * <b>发布/热更落盘</b>：整体替换、拒绝非快照、不残留 staging。
 *
 * <p>守的是「一半新一半旧」：直接覆盖写时，中途失败会留下能通过哈希校验、
 * 但内容自相矛盾的目录 —— 这正是最难发现的一种损坏。
 */
public class SnapshotPublisherTest {

    @Test
    public void publishesAndReplacesExistingTarget() throws IOException {
        Path target = Files.createTempDirectory("publish-target-");
        Files.writeString(target.resolve("stale.json"), "old", StandardCharsets.UTF_8);

        Path source = snapshot("[{\"id\":1}]");
        SnapshotPublisher.publish(source, target);

        assertTrue(Files.isRegularFile(target.resolve("manifest.jsonl")));
        assertTrue(Files.isRegularFile(target.resolve("item_tbcurrency.json")));
        assertFalse("旧文件必须被整体替换掉", Files.exists(target.resolve("stale.json")));
        assertNoStaging(target);
    }

    @Test
    public void rejectsDirectoryWithoutManifest() throws IOException {
        Path target = Files.createTempDirectory("publish-target-");
        Path source = Files.createTempDirectory("not-a-snapshot-");
        Files.writeString(source.resolve("x.json"), "{}", StandardCharsets.UTF_8);
        try {
            SnapshotPublisher.publish(source, target);
            fail("没有 manifest.jsonl 的目录不能发布");
        } catch (ConfigTableException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("缺 manifest.jsonl"));
        }
        assertNoStaging(target);
    }

    @Test
    public void keepsTargetIntactWhenSourceIsInvalid() throws IOException {
        Path target = Files.createTempDirectory("publish-target-");
        Files.writeString(target.resolve("keep.json"), "keep", StandardCharsets.UTF_8);

        Path source = Files.createTempDirectory("not-a-snapshot-");
        try {
            SnapshotPublisher.publish(source, target);
            fail("应当失败");
        } catch (ConfigTableException expected) {
            // 预期
        }
        assertEquals("keep", Files.readString(target.resolve("keep.json")));
    }

    private static Path snapshot(String content) throws IOException {
        Path dir = Files.createTempDirectory("snapshot-");
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("item_tbcurrency.json"), bytes);
        ConfigManifest.write(dir, List.of(new ConfigManifest.Entry(
                "currency", "item_tbcurrency.json", ConfigManifest.sha256Hex(bytes), bytes.length)));
        return dir;
    }

    private static void assertNoStaging(Path target) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        String prefix = target.getFileName() + ".staging-";
        try (var stream = Files.list(parent)) {
            long leftovers = stream.filter(p -> p.getFileName().toString().startsWith(prefix)).count();
            assertEquals("失败或成功后都不应该残留 staging 目录", 0, leftovers);
        }
    }
}
