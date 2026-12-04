package com.zyd.game.config.export;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link ManifestWriter} 的用例：清单格式、排序、sha256。
 *
 * <p>清单是「这批产物完整」的凭证，所以它的两条性质必须钉住：
 * <b>按表名排序</b>（否则 diff 里顺序会跳）与 <b>不含时间戳</b>（否则每次导出都变）。
 */
public class ManifestWriterTest {

    @Test
    public void 清单按表名排序且格式固定() {
        byte[] bytes = ManifestWriter.render(List.of(
                new ManifestWriter.Entry("prop", "prop.jsonl", 3, "aa"),
                new ManifestWriter.Entry("currency", "currency.jsonl", 1, "bb")));

        String text = new String(bytes, StandardCharsets.UTF_8);
        String[] lines = text.split("\n");
        assertEquals(2, lines.length);
        assertEquals("{\"format\":1,\"table\":\"currency\",\"file\":\"currency.jsonl\","
                + "\"rows\":1,\"sha256\":\"bb\"}", lines[0]);
        assertEquals("{\"format\":1,\"table\":\"prop\",\"file\":\"prop.jsonl\","
                + "\"rows\":3,\"sha256\":\"aa\"}", lines[1]);
    }

    @Test
    public void 清单不含时间戳() {
        byte[] bytes = ManifestWriter.render(List.of(
                new ManifestWriter.Entry("prop", "prop.jsonl", 1, "aa")));

        String text = new String(bytes, StandardCharsets.UTF_8);
        assertTrue("清单里不应出现时间字段（否则每次导出都变）：" + text,
                !text.contains("time") && !text.contains("Time") && !text.contains("date"));
    }

    @Test
    public void sha256是标准算法的小写十六进制() {
        // 空内容的 SHA-256 是公开的已知值，用它确认没有把算法或大小写写错。
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                ManifestWriter.sha256(new byte[0]));
    }

    @Test
    public void 同样内容同样hash() {
        byte[] content = "{\"id\":1}\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(ManifestWriter.sha256(content), ManifestWriter.sha256(content.clone()));
    }
}
