package com.zyd.game.rpc.warzone.store;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.warzone.placement.PinOverride;

/**
 * {@code PinOverrides} 文本格式的验收。
 *
 * <p>格式错误的处置是「抛」而不是「当作没有指定」：把一段看不懂的指定当成空，
 * 会让本该钉住的全服唯一域被自动分片摊到多台机器上，而那种错误在活动开始前完全看不出来。
 */
public class PinOverridesTextTest {

    @Test
    public void emptyTextMeansNoPins() {
        assertTrue(PinOverridesText.parse(null).isEmpty());
        assertTrue(PinOverridesText.parse("  ").isEmpty());
        assertEquals("", PinOverridesText.format(List.of()));
    }

    @Test
    public void threeKindsShouldRoundTrip() {
        List<PinOverride> pins = List.of(
                new PinOverride.AllGroups("cross-core-1"),
                new PinOverride.SpecificGroup(3, "cross-vip-1"),
                new PinOverride.ZoneRange(1, 100, "cross-1"));

        String text = PinOverridesText.format(pins);

        assertEquals("ALL=cross-core-1;GROUP=3@cross-vip-1;ZONE=1-100@cross-1", text);
        assertEquals(pins, PinOverridesText.parse(text));
    }

    @Test
    public void nodeIdsWithDashesShouldSurvive() {
        List<PinOverride> pins = List.of(new PinOverride.ZoneRange(101, 200, "cross-core-2"));
        assertEquals(pins, PinOverridesText.parse(PinOverridesText.format(pins)));
    }

    @Test
    public void unknownKindShouldFailLoudly() {
        try {
            PinOverridesText.parse("WHATEVER=cross-1");
            fail("不认识的类型必须抛（静默忽略会让指定失效而没人知道）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("WHATEVER"));
            assertTrue(expected.getMessage().contains("ALL / GROUP / ZONE"));
        }
    }

    @Test
    public void malformedSegmentsShouldFailLoudly() {
        assertFails("ALL", "缺少等号");
        assertFails("GROUP=abc@cross-1", "不是整数");
        assertFails("ZONE=100-1@cross-1", "不能小于");
        assertFails("ZONE=1-100@", "最小-最大@节点");
    }

    private static void assertFails(String text, String expectedFragment) {
        try {
            PinOverridesText.parse(text);
            fail("非法格式必须抛：" + text);
        } catch (IllegalArgumentException expected) {
            assertTrue("消息应包含「" + expectedFragment + "」，实际：" + expected.getMessage(),
                    expected.getMessage().contains(expectedFragment));
        }
    }
}
