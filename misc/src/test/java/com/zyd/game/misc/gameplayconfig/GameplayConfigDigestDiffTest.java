package com.zyd.game.misc.gameplayconfig;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

import org.junit.Test;

/**
 * 摘要与差异的<b>纯逻辑</b>用例：不需要库，因此每次构建都会跑。
 *
 * <p><b>为什么这两件事必须单独钉住</b>：它们决定了两件会静默出错的判断 ——
 * <ul>
 *   <li>摘要不稳（例如按 {@code HashMap} 的迭代顺序算）：同一份内容会算出两个摘要，
 *       表现为「什么都没改，版本号却一直涨」，每个客户端都要白拉一遍；</li>
 *   <li>差异算错：{@code DiffSummary} 是运维判断「这次发布到底动了什么」的唯一线索，
 *       算错不会报错，只会让人相信一个假的结论。</li>
 * </ul>
 */
public class GameplayConfigDigestDiffTest {

    @Test
    public void digestIsIndependentOfInsertionOrder() {
        Map<String, String> forward = new LinkedHashMap<String, String>();
        forward.put("a", "1");
        forward.put("b", "2");
        forward.put("c", "3");

        Map<String, String> backward = new LinkedHashMap<String, String>();
        backward.put("c", "3");
        backward.put("b", "2");
        backward.put("a", "1");

        assertEquals("同一份内容必须算出同一个摘要（否则「没改也涨版本」）",
                GameplayConfigDigest.of(forward), GameplayConfigDigest.of(backward));
        assertEquals("摘要长度与 CHAR(64) 列一致", GameplayConfigDigest.HEX_LENGTH,
                GameplayConfigDigest.of(forward).length());
        assertTrue("小写十六进制", GameplayConfigDigest.of(forward).matches("[0-9a-f]{64}"));
    }

    @Test
    public void digestChangesWhenValueChanges() {
        Map<String, String> before = Map.of("a", "1");
        Map<String, String> after = Map.of("a", "2");
        assertNotEquals("值变了摘要必须变（幂等判定全靠它）",
                GameplayConfigDigest.of(before), GameplayConfigDigest.of(after));
    }

    @Test
    public void digestTreatsMissingValueAsEmpty() {
        Map<String, String> nullValue = new LinkedHashMap<String, String>();
        nullValue.put("a", null);
        assertEquals("null 值按空串算（库里 Value 是 NOT NULL，出现 null 只可能是调用方漏填）",
                GameplayConfigDigest.of(Map.of("a", "")), GameplayConfigDigest.of(nullValue));
    }

    @Test
    public void diffCountsAddedRemovedChanged() {
        Map<String, String> before = new TreeMap<String, String>();
        before.put("keep", "same");
        before.put("modify", "old");
        before.put("drop", "gone");

        Map<String, String> after = new TreeMap<String, String>();
        after.put("keep", "same");
        after.put("modify", "new");
        after.put("add1", "x");
        after.put("add2", "y");

        GameplayConfigDiff diff = GameplayConfigDiff.between(before, after);
        assertEquals("新增 2 条", 2, diff.added());
        assertEquals("删除 1 条", 1, diff.removed());
        assertEquals("修改 1 条", 1, diff.changed());
        assertEquals("总数", 4, diff.total());
        assertEquals("摘要形如 +2 -1 ~1 keys=…", "+2 -1 ~1 keys=add1,add2,drop,modify", diff.summary());
    }

    @Test
    public void diffIsEmptyWhenNothingChanged() {
        Map<String, String> content = Map.of("a", "1", "b", "2");
        GameplayConfigDiff diff = GameplayConfigDiff.between(content, new LinkedHashMap<String, String>(content));
        assertTrue(diff.isEmpty());
        assertEquals("没有变化时摘要必须是空串（而不是 +0 -0 ~0，那会让人以为发布了一次）", "", diff.summary());
    }

    @Test
    public void diffKeepsAtMostFiveSamples() {
        Map<String, String> before = Map.of();
        Map<String, String> after = new TreeMap<String, String>();
        for (int index = 0; index < 9; index++) {
            after.put("k" + index, "v");
        }
        GameplayConfigDiff diff = GameplayConfigDiff.between(before, after);
        assertEquals("首次发布：全部是新增", 9, diff.added());
        assertEquals("样例只留 5 个", GameplayConfigDiff.SAMPLE_LIMIT, diff.sampleKeys().size());
        assertTrue("样例按键升序，否则同一份变化两次发布会给出不同样例：" + diff.summary(),
                diff.summary().contains("keys=k0,k1,k2,k3,k4"));
        assertTrue("还有更多时要有省略号", diff.summary().endsWith("…"));
    }

    @Test
    public void versionSummaryShowsUnpublishedAsVersionZero() {
        GameplayConfigVersion version = new GameplayConfigVersion("reward", 0, "", 0, "", "", 0);
        assertFalse("version=0 表示从未发布", version.published());
        assertTrue("摘要里要能看出没发布过：" + version.summary(), version.summary().contains("version=0"));
    }
}
