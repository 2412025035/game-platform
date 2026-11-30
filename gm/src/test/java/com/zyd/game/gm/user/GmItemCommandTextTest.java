package com.zyd.game.gm.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 意图文本（{@code gm_item_command.ItemsText}）的往返与坏数据处置。
 *
 * <p>这一列只服务「重启后按原样重放」，所以两个方向都要确定：
 * 编码必须是规范形态（排序 + 合并已在 {@link GmItemCommand} 里做完），
 * 解码遇到被手工改坏的行必须<b>报错并指出是哪一段</b>，而不是解成 0 继续发放。
 */
class GmItemCommandTextTest {

    private static GmItemCommand.Row row(String type, int defineId, long amount) {
        return new GmItemCommand.Row(type, defineId, amount);
    }

    @Test
    void roundTripsNormalizedRows() {
        List<GmItemCommand.Row> rows = List.of(row("currency", 1, 500), row("prop", 42, 3));

        String text = GmItemCommandText.encode(rows);

        assertEquals("currency:1:500;prop:42:3", text);
        assertEquals(rows, GmItemCommandText.decode(text));
    }

    @Test
    void decodesSingleRowAndLargeAmount() {
        assertEquals(List.of(row("currency", 1101004, Long.MAX_VALUE)),
                GmItemCommandText.decode("currency:1101004:" + Long.MAX_VALUE));
    }

    @Test
    void rejectsEmptyText() {
        assertThrows(IllegalStateException.class, () -> GmItemCommandText.decode(""));
        assertThrows(IllegalStateException.class, () -> GmItemCommandText.decode(null));
    }

    @Test
    void rejectsMalformedSegments() {
        // 缺段 / 多段 / 非数字：都是「有人改过这张表」，要报出原文，不能猜。
        IllegalStateException missing = assertThrows(IllegalStateException.class,
                () -> GmItemCommandText.decode("currency:1"));
        assertTrue(missing.getMessage().contains("currency:1"), missing.getMessage());

        assertThrows(IllegalStateException.class, () -> GmItemCommandText.decode("currency:1:2:3"));

        IllegalStateException notNumber = assertThrows(IllegalStateException.class,
                () -> GmItemCommandText.decode("currency:x:2"));
        assertTrue(notNumber.getMessage().contains("currency:x:2"), notNumber.getMessage());
    }

    @Test
    void rejectsNonPositiveAmountFromTamperedText() {
        // 数量 0 在库层面是合法整数，但业务上不该出现：解码时由 Row 的校验挡住。
        assertThrows(IllegalArgumentException.class, () -> GmItemCommandText.decode("currency:1:0"));
    }
}
