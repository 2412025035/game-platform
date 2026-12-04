package com.zyd.game.misc.storage.append;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@link Outbox}：<b>按段写、按段删、启动扫描、上限拒绝、坏行保留文件</b>。
 */
public class OutboxTest {

    private Path directory;

    @Before
    public void setUp() throws IOException {
        directory = Files.createTempDirectory("outbox-test");
    }

    @After
    public void tearDown() throws IOException {
        deleteRecursively(directory);
    }

    @Test
    public void appendDrainDeletesSegments() {
        Outbox<Row> outbox = new Outbox<>(directory, "o", CODEC, 4_096L, 1_048_576L);
        for (int i = 1; i <= 3; i++) {
            assertTrue(outbox.append(new Row(i, "r" + i)));
        }
        assertEquals(3, outbox.pendingRows());
        assertEquals(1, outbox.segments());

        List<Long> consumed = new ArrayList<>();
        int rows = outbox.drain(10, batch -> batch.forEach(row -> consumed.add(row.id())));
        assertEquals(3, rows);
        assertEquals(List.of(1L, 2L, 3L), consumed);
        assertEquals(0, outbox.pendingRows());
        assertEquals(0, outbox.segments());
        assertEquals(0L, outbox.totalBytes());
        outbox.close();
    }

    @Test
    public void segmentRotationKeepsOrder() {
        // 单段上限 1 字节：每行都会触发换段。
        Outbox<Row> outbox = new Outbox<>(directory, "o", CODEC, 1L, 1_048_576L);
        for (int i = 1; i <= 3; i++) {
            outbox.append(new Row(i, "r" + i));
        }
        assertEquals(3, outbox.segments());

        List<Long> consumed = new ArrayList<>();
        outbox.drain(10, batch -> batch.forEach(row -> consumed.add(row.id())));
        assertEquals(List.of(1L, 2L, 3L), consumed);
        assertEquals(0, outbox.segments());
        outbox.close();
    }

    @Test
    public void maxBytesRejects() {
        Outbox<Row> outbox = new Outbox<>(directory, "o", CODEC, 10L, 10L);
        assertFalse("一行就超过上限时必须拒绝", outbox.append(new Row(1, "0123456789")));
        assertEquals(0, outbox.pendingRows());
        outbox.close();
    }

    @Test
    public void startupScanCountsLeftovers() {
        Outbox<Row> first = new Outbox<>(directory, "o", CODEC, 4_096L, 1_048_576L);
        first.append(new Row(1, "a"));
        first.append(new Row(2, "b"));
        first.close();

        Outbox<Row> second = new Outbox<>(directory, "o", CODEC, 4_096L, 1_048_576L);
        assertEquals(2, second.pendingRows());
        second.close();
    }

    @Test
    public void malformedLineKeepsFile() throws IOException {
        Outbox<Row> outbox = new Outbox<>(directory, "o", CODEC, 4_096L, 1_048_576L);
        outbox.append(new Row(1, "a"));
        outbox.close();
        Path segment = onlySegment();
        Files.writeString(segment, "not-json\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);

        try {
            outbox.drain(10, batch -> { });
            fail("坏行必须抛，不能静默丢");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("无法解码"));
        }
        assertEquals("内容读不出来时文件必须保留，等人处理", 1, outbox.segments());
        outbox.close();
    }

    @Test
    public void drainFailureKeepsFile() {
        Outbox<Row> outbox = new Outbox<>(directory, "o", CODEC, 4_096L, 1_048_576L);
        outbox.append(new Row(1, "a"));
        try {
            outbox.drain(10, batch -> {
                throw new RuntimeException("库不可用");
            });
            fail("回放失败必须抛");
        } catch (RuntimeException expected) {
            assertEquals("库不可用", expected.getMessage());
        }
        assertEquals(1, outbox.segments());
        assertEquals(1, outbox.pendingRows());
        outbox.close();
    }

    private Path onlySegment() throws IOException {
        try (var stream = Files.newDirectoryStream(directory, "o-*.jsonl")) {
            for (Path path : stream) {
                return path;
            }
        }
        throw new IllegalStateException("没有段文件");
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        if (Files.isDirectory(path)) {
            try (var stream = Files.newDirectoryStream(path)) {
                for (Path child : stream) {
                    deleteRecursively(child);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    private record Row(long id, String text) {
    }

    private static final JournalCodec<Row> CODEC = new JournalCodec<>() {

        @Override
        public Map<String, Object> encode(Row row) {
            return Map.of("id", row.id(), "text", row.text());
        }

        @Override
        public Row decode(Map<String, Object> row) {
            return new Row(((Number) row.get("id")).longValue(), String.valueOf(row.get("text")));
        }
    };
}
