package com.zyd.game.gameserver.user.playstate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.junit.Test;

/**
 * {@link OwnerPlayState} / {@link OwnerPlayStates} 的判定语义（纯逻辑，不连库）。
 *
 * <h2>为什么值得单独测</h2>
 * 这里是"封禁到底生效了没有"的唯一判据，而算错的两个方向都很糟：
 * <ul>
 *   <li>算成<b>生效</b>：正常玩家登不上（客诉）；</li>
 *   <li>算成<b>不生效</b>：被封的人照常上线（更糟，而且没人发现）。</li>
 * </ul>
 * 两条都不报错，只在结果上体现。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link OwnerPlayState#isEffective()} 的 {@code nowTime.before(endTime)} 改成 {@code !nowTime.after(endTime)}
 * → {@link #endTimeIsExclusive()} 红；把 {@code getInt != 0} 的永久判定去掉 → {@link #foreverNeverExpires()} 红。
 */
public class OwnerPlayStatesTest {

    private static final long T0 = 1_700_000_000_000L;

    private static Date at(long offsetMs) {
        return new Date(T0 + offsetMs);
    }

    private static OwnerPlayState state(PlayState playState, boolean forever, long startMs, long endMs) {
        return new OwnerPlayState(1L, playState, forever, at(startMs), at(endMs), at(0L));
    }

    @Test
    public void effectiveWithinTheWindow() {
        OwnerPlayState window = state(PlayState.FREEZE, false, -1_000L, 60_000L);
        assertTrue("区间内生效", window.isEffective());
        assertEquals("剩余秒数", 60L, window.getRemainSeconds());
    }

    @Test
    public void startTimeIsInclusive() {
        OwnerPlayState starting = new OwnerPlayState(1L, PlayState.FREEZE, false,
                at(0L), at(60_000L), at(0L));
        assertTrue("起点那一刻算生效（左闭）", starting.isEffective());
    }

    @Test
    public void endTimeIsExclusive() {
        OwnerPlayState ending = new OwnerPlayState(1L, PlayState.FREEZE, false,
                at(-60_000L), at(0L), at(0L));
        assertFalse("到期那一刻即失效（右开）—— 多封一秒就是多一秒的客诉", ending.isEffective());
        assertEquals("不生效时剩余秒数为 0", 0L, ending.getRemainSeconds());
    }

    @Test
    public void notYetStartedIsNotEffective() {
        OwnerPlayState future = state(PlayState.FORBIDDEN_CHAT, false, 10_000L, 60_000L);
        assertFalse("还没开始不算生效", future.isEffective());
    }

    @Test
    public void foreverNeverExpires() {
        OwnerPlayState forever = state(PlayState.FREEZE, true, -100_000L, -50_000L);
        assertTrue("永久封禁与时间窗口无关", forever.isEffective());
        assertEquals("永久返回 MAX_VALUE", Long.MAX_VALUE, forever.getRemainSeconds());
    }

    @Test
    public void nonePlaceholderIsNeverEffective() {
        OwnerPlayState none = OwnerPlayState.none(1L, PlayState.FREEZE, at(0L));
        assertFalse("占位记录不生效", none.isEffective());
        assertEquals(0L, none.getRemainSeconds());
        assertEquals(PlayState.FREEZE, none.getPlayState());
    }

    @Test
    public void playStateIdsAreFrozen() {
        assertEquals("id 写在库里，不能改", 0, PlayState.PLAYER_NORMAL.getId());
        assertEquals(1, PlayState.FREEZE.getId());
        assertEquals(3, PlayState.FORBIDDEN_CHAT.getId());
        assertEquals(PlayState.FREEZE, PlayState.getPlayerState(1));
        assertNull("未知 id 返回 null（库里有历史脏值）", PlayState.getPlayerState(99));
        assertTrue("冻结优先级高于禁言", PlayState.FREEZE.isHigherPriorityThan(PlayState.FORBIDDEN_CHAT));
    }

    @Test
    public void lookupIsThrottledToFiveSeconds() {
        CountingRowSource source = new CountingRowSource();
        OwnerPlayStates states = new OwnerPlayStates(1L, source);

        assertFalse(states.isEffective(PlayState.FREEZE));
        assertEquals("首次必查", 1, source.calls);
        assertFalse(states.isEffective(PlayState.FREEZE));
        assertEquals("5 秒内不重复查库", 1, source.calls);
        states.forceUpdate();
        assertEquals("forceUpdate 立刻查", 2, source.calls);
    }

    @Test
    public void refreshMergesInsteadOfReplacing() {
        CountingRowSource source = new CountingRowSource();
        source.rows = new ArrayList<OwnerPlayState>(Arrays.asList(
                new OwnerPlayState(1L, PlayState.FREEZE, true, at(0L), at(0L), at(0L))));
        OwnerPlayStates states = new OwnerPlayStates(1L, source);
        assertTrue(states.isEffective(PlayState.FREEZE));

        source.rows = Collections.emptyList();
        states.forceUpdate();
        assertFalse("库里删掉的行要跟着消失（否则解封不生效）", states.isEffective(PlayState.FREEZE));
    }

    @Test
    public void nullRowsAreRejected() {
        CountingRowSource source = new CountingRowSource();
        source.rows = null;
        try {
            new OwnerPlayStates(1L, source).forceUpdate();
            fail("数据来源返回 null 必须抛 —— 静默当成\"没封禁\"等于一次连库失败就放人");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("ownerId"));
        }
    }

    @Test
    public void unknownPlayStateRowsAreSkipped() {
        CountingRowSource source = new CountingRowSource();
        source.rows = Arrays.asList(
                new OwnerPlayState(1L, null, true, at(0L), at(0L), at(0L)),
                new OwnerPlayState(1L, PlayState.FORBIDDEN_CHAT, true, at(0L), at(0L), at(0L)));
        OwnerPlayStates states = new OwnerPlayStates(1L, source);
        assertTrue("未知状态的行跳过，不影响其它行", states.isEffective(PlayState.FORBIDDEN_CHAT));
    }

    /** 假数据来源：记录调用次数，返回可控的行。 */
    private static final class CountingRowSource implements PlayStateRowSource {

        private int calls;

        private List<OwnerPlayState> rows = Collections.emptyList();

        @Override
        public List<OwnerPlayState> select(long ownerId) {
            calls++;
            return rows;
        }
    }
}
