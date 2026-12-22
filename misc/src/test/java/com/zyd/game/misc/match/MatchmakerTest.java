package com.zyd.game.misc.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

/** 凑桌裁决：房型过滤、评分窗口、FIFO 优先级。 */
public class MatchmakerTest {

    private record Intent(long userId, int zoneId, String roomType, int rating, long enqueuedAtMs)
            implements MatchIntent {
    }

    private static Intent intent(long userId, String roomType, int rating, long seq) {
        return new Intent(userId, 1, roomType, rating, seq);
    }

    @Test
    public void picksFirstThreeSameRoomType() {
        List<Intent> candidates = List.of(
                intent(1, "doudizhu", 0, 1),
                intent(2, "doudizhu", 0, 2),
                intent(3, "doudizhu", 0, 3));
        List<Intent> table = Matchmaker.pickTable(candidates, "doudizhu", 3);
        assertEquals(List.of(1L, 2L, 3L), table.stream().map(Intent::userId).toList());
    }

    @Test
    public void filtersDifferentRoomType() {
        List<Intent> candidates = List.of(
                intent(1, "doudizhu", 0, 1),
                intent(2, "other", 0, 2),
                intent(3, "doudizhu", 0, 3),
                intent(4, "doudizhu", 0, 4));
        List<Intent> table = Matchmaker.pickTable(candidates, "doudizhu", 3);
        assertEquals(List.of(1L, 3L, 4L), table.stream().map(Intent::userId).toList());
    }

    @Test
    public void rejectsRatingOutsideWindow() {
        List<Intent> candidates = List.of(
                intent(1, "doudizhu", 1000, 1),
                intent(2, "doudizhu", 1001, 2),
                intent(3, "doudizhu", 1500, 3),
                intent(4, "doudizhu", 1002, 4));
        assertTrue("1500 超出窗口，跳过它继续凑后面的人",
                Matchmaker.pickTable(candidates, "doudizhu", 3, 100).stream()
                        .map(Intent::userId).toList().equals(List.of(1L, 2L, 4L)));
    }

    @Test
    public void returnsEmptyWhenNotEnoughPlayers() {
        List<Intent> candidates = List.of(
                intent(1, "doudizhu", 0, 1),
                intent(2, "doudizhu", 0, 2));
        assertTrue(Matchmaker.pickTable(candidates, "doudizhu", 3).isEmpty());
    }

    @Test
    public void windowIsInclusive() {
        List<Intent> candidates = List.of(
                intent(1, "doudizhu", 1000, 1),
                intent(2, "doudizhu", 1200, 2),
                intent(3, "doudizhu", 1300, 3));
        assertEquals("窗口 300 含端点",
                List.of(1L, 2L, 3L),
                Matchmaker.pickTable(candidates, "doudizhu", 3, 300).stream()
                        .map(Intent::userId).toList());
    }
}
