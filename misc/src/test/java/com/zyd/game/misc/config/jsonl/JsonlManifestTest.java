package com.zyd.game.misc.config.jsonl;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link JsonlManifest} 的用例：正常比对通过，以及五种「部署不完整」都要在启动期拒绝。
 *
 * <p>这五种分别是：清单缺失、清单里没有这张表、登记的文件不存在、sha256 不符、
 * format 版本不认识。它们的共同后果是「产物可能不是当初生成的那一份」——
 * 继续跑只会让错误出现在更晚的地方。
 */
public class JsonlManifestTest {

    private Path dir;

    private static final String CURRENCY = "{\"id\":1101001,\"name\":\"铜钱\"}\n";

    @Before
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("jsonl-manifest");
    }

    @After
    public void cleanup() throws IOException {
        if (dir == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private void writeArtifactAndManifest(String artifactName, String content, String hashOverride)
            throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve(artifactName), bytes);
        String hash = hashOverride != null ? hashOverride : JsonlManifest.sha256(bytes);
        Files.writeString(dir.resolve(JsonlManifest.FILE_NAME),
                "{\"format\":1,\"table\":\"currency\",\"file\":\"" + artifactName
                        + "\",\"rows\":1,\"sha256\":\"" + hash + "\"}\n",
                StandardCharsets.UTF_8);
    }

    @Test
    public void 哈希一致时通过() throws IOException {
        writeArtifactAndManifest("currency.jsonl", CURRENCY, null);

        JsonlManifest.verify(dir, "currency");
    }

    @Test
    public void 清单缺失时报错() {
        try {
            JsonlManifest.verify(dir, "currency");
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("清单缺失"));
        } catch (IOException e) {
            fail("不该是 IO 异常：" + e);
        }
    }

    @Test
    public void 清单里没有这张表时报错() throws IOException {
        writeArtifactAndManifest("currency.jsonl", CURRENCY, null);

        try {
            JsonlManifest.verify(dir, "prop");
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("没有表「prop」"));
        }
    }

    @Test
    public void 产物被改过时报错并给出两个哈希() throws IOException {
        writeArtifactAndManifest("currency.jsonl", CURRENCY, null);
        // 导出之后又有人手改了一个字符
        Files.writeString(dir.resolve("currency.jsonl"), CURRENCY + " ", StandardCharsets.UTF_8);

        try {
            JsonlManifest.verify(dir, "currency");
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("sha256 与清单不符"));
            assertTrue(e.getMessage(), e.getMessage().contains("实际="));
        }
    }

    @Test
    public void 登记的文件不存在时报错() throws IOException {
        Files.writeString(dir.resolve(JsonlManifest.FILE_NAME),
                "{\"format\":1,\"table\":\"currency\",\"file\":\"currency.jsonl\","
                        + "\"rows\":1,\"sha256\":\"00\"}\n",
                StandardCharsets.UTF_8);

        try {
            JsonlManifest.verify(dir, "currency");
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("文件不存在"));
        }
    }

    @Test
    public void format版本不认识时报错() throws IOException {
        Files.writeString(dir.resolve(JsonlManifest.FILE_NAME),
                "{\"format\":2,\"table\":\"currency\",\"file\":\"currency.jsonl\","
                        + "\"rows\":1,\"sha256\":\"00\"}\n",
                StandardCharsets.UTF_8);

        try {
            JsonlManifest.verify(dir, "currency");
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("format=2"));
        }
    }

    @Test
    public void 同一张表在清单里出现两次时报错() throws IOException {
        Files.writeString(dir.resolve(JsonlManifest.FILE_NAME),
                "{\"format\":1,\"table\":\"currency\",\"file\":\"a.jsonl\",\"rows\":1,\"sha256\":\"00\"}\n"
                        + "{\"format\":1,\"table\":\"currency\",\"file\":\"b.jsonl\",\"rows\":1,\"sha256\":\"00\"}\n",
                StandardCharsets.UTF_8);

        try {
            JsonlManifest.read(dir.resolve(JsonlManifest.FILE_NAME));
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("重复"));
        }
    }

    @Test
    public void 读清单返回按文件顺序的记录() throws IOException {
        Files.writeString(dir.resolve(JsonlManifest.FILE_NAME),
                "{\"format\":1,\"table\":\"currency\",\"file\":\"currency.jsonl\",\"rows\":188,\"sha256\":\"aa\"}\n"
                        + "{\"format\":1,\"table\":\"prop\",\"file\":\"prop.jsonl\",\"rows\":1458,\"sha256\":\"bb\"}\n",
                StandardCharsets.UTF_8);

        Map<String, JsonlManifest.Entry> entries =
                JsonlManifest.read(dir.resolve(JsonlManifest.FILE_NAME));

        assertEquals(2, entries.size());
        assertEquals(188, entries.get("currency").rows());
        assertEquals("prop.jsonl", entries.get("prop").file());
    }
}
