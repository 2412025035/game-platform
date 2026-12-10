package com.zyd.game.gameserver.user.login;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;

/**
 * {@link UserIdZoneConfirmation} 的三条拒绝路径与两条通过路径（纯逻辑，不碰库、不碰单例）。
 *
 * <h2>为什么值得单独钉住</h2>
 * 这里的判定错了不会抛异常，只会让登录在更远的地方失败：
 * <ul>
 *   <li>复用旧模型的号（{@code user4zone<N>} 的 6 位 id）→ {@code isUserInZone} 返回 false，
 *       玩家看到 {@code USER_NOT_EXISTS}，排查方向会跑到「区服配置」上；</li>
 *   <li>前缀与映射区号不一致 → 玩家的号属于 A 区、映射却记在 B 区，
 *       数据读写会落到 {@code user_z<A>} 而归属判定按 B 区走。</li>
 * </ul>
 * 两条都在 {@code Account2Zone} 里看不出问题（记录本身合法），只有这条判定能提前拦住。
 */
public class UserIdZoneConfirmationTest {

    private static final List<Integer> UNIT_7_8 = Arrays.asList(Integer.valueOf(7), Integer.valueOf(8));

    @Test
    public void existingUserIdIsReusedWhenPrefixMatchesMappedZone() {
        long userId = ZoneUserIdCodec.encode(7, 123);

        long confirmed = UserIdZoneConfirmation.confirmExisting(userId, 7, UNIT_7_8);

        assertEquals("确认通过时原样返回 userId", userId, confirmed);
    }

    @Test
    public void legacySixDigitUserIdIsRejectedLoudly() {
        try {
            UserIdZoneConfirmation.confirmExisting(180_011L, 18, UNIT_7_8);
            fail("旧模型的 6 位号必须抛，不能悄悄复用");
        } catch (IllegalStateException expected) {
            assertTrue("消息要说清这是旧模型的号：" + expected.getMessage(),
                    expected.getMessage().contains("旧模型"));
            assertTrue("消息要带上 userId：" + expected.getMessage(),
                    expected.getMessage().contains("180011"));
        }
    }

    @Test
    public void prefixDisagreeingWithMappedZoneIsRejected() {
        long userId = ZoneUserIdCodec.encode(8, 5);

        try {
            UserIdZoneConfirmation.confirmExisting(userId, 7, UNIT_7_8);
            fail("前缀 8 与映射区号 7 不一致时必须抛");
        } catch (IllegalStateException expected) {
            assertTrue("消息要指出前缀与映射区号不一致：" + expected.getMessage(),
                    expected.getMessage().contains("不一致"));
            assertTrue(expected.getMessage().contains("区号前缀"));
        }
    }

    @Test
    public void userIdOfZoneOutsideTheUnitIsRejected() {
        long userId = ZoneUserIdCodec.encode(9, 5);

        try {
            UserIdZoneConfirmation.confirmExisting(userId, 9, UNIT_7_8);
            fail("9 区不在本次登录的单元里，必须抛");
        } catch (IllegalStateException expected) {
            assertTrue("消息要指出不属于本单元：" + expected.getMessage(),
                    expected.getMessage().contains("不属于"));
        }
    }

    @Test
    public void creationZoneIsAcceptedWhenItBelongsToTheUnit() {
        assertEquals(8, UserIdZoneConfirmation.confirmCreationZone(8, UNIT_7_8));
    }

    @Test
    public void creationZoneOutsideTheUnitIsRejected() {
        try {
            UserIdZoneConfirmation.confirmCreationZone(9, Collections.singletonList(Integer.valueOf(7)));
            fail("建号区号不在单元里时必须抛（否则新号会落到别的单元的库）");
        } catch (IllegalStateException expected) {
            assertTrue("消息要指出不属于本单元：" + expected.getMessage(),
                    expected.getMessage().contains("不属于"));
            assertTrue(expected.getMessage().contains("zoneId=9"));
        }
    }
}
