package com.zyd.game.config.runtime;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * <b>快照 zip 的打包/解包</b>：确定性、越界拒绝、往返一致。
 *
 * <p>确定性这条不是洁癖：库里的 {@code SnapshotId} 是 manifest 哈希，而打包若带时间戳，
 * 同一份目录两次打包就不一致 —— 「同一份配置」在库里会变成两个不同的东西。
 */
public class SnapshotZipTest {

    @Test
    public void packIsDeterministicAndRoundTrips() throws IOException {
        Path dir = Files.createTempDirectory("zip-src-");
        byte[] data = "[{\"id\":1}]".getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("item_tbcurrency.json"), data);
        ConfigManifest.write(dir, List.of(new ConfigManifest.Entry(
                "currency", "item_tbcurrency.json", ConfigManifest.sha256Hex(data), data.length)));

        byte[] first = SnapshotZip.pack(dir);
        byte[] second = SnapshotZip.pack(dir);
        assertArrayEquals("同一份目录两次打包必须逐字节相同", first, second);

        Path target = Files.createTempDirectory("zip-out-");
        SnapshotZip.unpack(first, target);
        assertTrue(Files.isRegularFile(target.resolve("manifest.jsonl")));
        assertArrayEquals(data, Files.readAllBytes(target.resolve("item_tbcurrency.json")));
        assertEquals(ConfigManifest.snapshotId(dir), ConfigManifest.snapshotId(target));
    }

    @Test
    public void unpackRejectsPathTraversal() throws IOException {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("../../escaped.txt"));
            zip.write("x".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Path target = Files.createTempDirectory("zip-evil-");
        try {
            SnapshotZip.unpack(bytes.toByteArray(), target);
            fail("zip 里的 ../ 必须被拒绝");
        } catch (ConfigTableException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("越界路径"));
        }
    }
}
