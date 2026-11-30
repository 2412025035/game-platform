package com.zyd.game.gm.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 意图的规范化与摘要：<b>书写顺序不是内容</b>，而「换个人 / 换个原因」是新内容。
 *
 * <p>摘要决定「同一条命令」的判定：判定错了两个方向都有代价 —— 过松会把不同命令当成重试
 * （第二次内容被静默丢掉），过紧会把同一笔重试判成冲突（操作员只能换 id 重发，等于绕过判重）。
 */
class GmItemCommandTest {

    private static GmItemCommand.Row row(String type, int defineId, long amount) {
        return new GmItemCommand.Row(type, defineId, amount);
    }

    @Test
    void digestIgnoresWritingOrder() {
        String a = GmItemCommand.digestOf(7L, "GM_GRANT",
                List.of(row("currency", 1, 500), row("prop", 42, 3)));
        String b = GmItemCommand.digestOf(7L, "GM_GRANT",
                List.of(row("prop", 42, 3), row("currency", 1, 500)));

        assertEquals(a, b, "同一批物品换个书写顺序必须得到同一个摘要");
    }

    @Test
    void digestMergesDuplicateRowsOfSameItem() {
        // 录入成两行 5 与一行 10 是同一批东西；游戏服侧也按「用户 + 物品」合并。
        String split = GmItemCommand.digestOf(7L, "GM_GRANT",
                List.of(row("currency", 1, 5), row("currency", 1, 5)));
        String whole = GmItemCommand.digestOf(7L, "GM_GRANT", List.of(row("currency", 1, 10)));

        assertEquals(whole, split);
    }

    @Test
    void digestChangesWithTargetUserAndReason() {
        List<GmItemCommand.Row> items = List.of(row("currency", 1, 500));

        assertNotEquals(GmItemCommand.digestOf(7L, "GM_GRANT", items),
                GmItemCommand.digestOf(8L, "GM_GRANT", items),
                "发给另一个玩家是另一件事");
        assertNotEquals(GmItemCommand.digestOf(7L, "GM_GRANT", items),
                GmItemCommand.digestOf(7L, "GM_COMPENSATE", items),
                "换个原因也是另一件事（审计里要分得开）");
    }

    @Test
    void acceptedNormalizesAndSortsItems() {
        GmItemCommand command = GmItemCommand.accepted("cmd-1", "alice", 7L, "GM_GRANT",
                List.of(row("prop", 42, 3), row("currency", 1, 500)), 1000L);

        assertEquals(List.of(row("currency", 1, 500), row("prop", 42, 3)), command.items());
        assertEquals(GmItemCommandStatus.ACCEPTED, command.status());
        assertEquals(0, command.attemptCount());
        assertTrue(command.resultCode() == null && command.resultDetail() == null);
        assertEquals(1000L, command.createdAtMs());
        assertEquals(1000L, command.updatedAtMs());
    }

    @Test
    void rejectsBadShapes() {
        // 参数错必须在落库之前暴露：一条非法命令留在库里，恢复流程会把它当成「待发放」。
        assertThrows(IllegalArgumentException.class,
                () -> new GmItemCommand.Row("currency", 0, 1), "defineId 必须为正");
        assertThrows(IllegalArgumentException.class,
                () -> new GmItemCommand.Row("currency", 1, 0), "数量必须为正");
        assertThrows(IllegalArgumentException.class,
                () -> new GmItemCommand.Row("Currency", 1, 1), "种类名必须是小写形态");
        assertThrows(IllegalArgumentException.class,
                () -> new GmItemCommand.Row("cur rency", 1, 1), "种类名不能带空格（进意图文本的分隔符风险）");
        assertThrows(IllegalArgumentException.class,
                () -> GmItemCommand.accepted("cmd 1", "alice", 7L, "GM_GRANT",
                        List.of(row("currency", 1, 1)), 1000L), "commandId 形态非法");
        assertThrows(IllegalArgumentException.class,
                () -> GmItemCommand.accepted("cmd-1", " ", 7L, "GM_GRANT",
                        List.of(row("currency", 1, 1)), 1000L), "没有操作员的发放无法追责");
        assertThrows(IllegalArgumentException.class,
                () -> GmItemCommand.accepted("cmd-1", "alice", 0L, "GM_GRANT",
                        List.of(row("currency", 1, 1)), 1000L), "userId 必须为正");
        assertThrows(IllegalArgumentException.class,
                () -> GmItemCommand.accepted("cmd-1", "alice", 7L, "",
                        List.of(row("currency", 1, 1)), 1000L), "reason 必须非空");
        assertThrows(IllegalArgumentException.class,
                () -> GmItemCommand.accepted("cmd-1", "alice", 7L, "GM_GRANT", List.of(), 1000L),
                "空命令不该被受理");
    }

    @Test
    void statusSemantics() {
        assertTrue(GmItemCommandStatus.COMMITTED.isFinal());
        assertTrue(GmItemCommandStatus.REJECTED.isFinal());
        assertTrue(GmItemCommandStatus.EXPIRED.isFinal());
        assertTrue(GmItemCommandStatus.CANCELLED.isFinal());
        assertTrue(!GmItemCommandStatus.ACCEPTED.isFinal(), "ACCEPTED 未定案");
        assertTrue(!GmItemCommandStatus.PROCESSING.isFinal(), "PROCESSING 未定案");
        assertTrue(!GmItemCommandStatus.UNKNOWN.isFinal(), "UNKNOWN 未定案：要先按原身份再查");

        assertTrue(GmItemCommandStatus.ACCEPTED.isDispatchable());
        assertTrue(GmItemCommandStatus.UNKNOWN.isDispatchable(), "未定案可以按原身份重查");
        assertTrue(!GmItemCommandStatus.PROCESSING.isDispatchable(),
                "PROCESSING 要先过租约判定，否则两个操作员同时点重试会各发一次");
        assertTrue(!GmItemCommandStatus.COMMITTED.isDispatchable());
    }
}
