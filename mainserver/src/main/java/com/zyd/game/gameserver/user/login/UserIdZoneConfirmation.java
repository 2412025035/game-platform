package com.zyd.game.gameserver.user.login;

import java.util.Collection;
import java.util.Objects;

import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;

/**
 * <b>后门登录「这个用户落在哪个区」的判定</b>：<b>由登录接口自己确认</b>，不盲信请求里的 zoneId。
 *
 * <h2>两条规则</h2>
 * <ol>
 *   <li><b>已有映射</b>（{@code Account2Zone} 里有这个账号在该单元内的 userId）：以<b>映射的区号</b>
 *       为准 —— 玩家注册在哪个区就永远是那个区（合服后 id 前缀不迁移）。但复用它之前必须确认
 *       {@code userId} 的十进制前缀与映射区号一致，否则说明这条记录是旧模型留下的，
 *       必须<b>响亮失败</b>（否则登录会在更远的 {@code isUserInZone} 处以 {@code USER_NOT_EXISTS}
 *       的形式失败，排查方向会跑到「区服配置」上）；</li>
 *   <li><b>没有映射</b>（首次登录）：用<b>请求解析出的区服</b>作为原始区号，但必须确认它属于
 *       本次登录的合服单元 —— 不属于就说明请求的 zoneId 与解析出的单元对不上，直接失败。</li>
 * </ol>
 *
 * <h2>为什么单独成类</h2>
 * 判定是纯函数（不碰库、不碰单例），这样「前缀不一致 / 旧号 / 区号不在单元里」三种拒绝路径
 * 都能用单测钉住；而它们正是「登录莫名其妙失败」的高发点。
 *
 * <p><b>并发</b>：无状态。
 */
final class UserIdZoneConfirmation {

    private UserIdZoneConfirmation() {
    }

    /**
     * 复用已有映射时确认 userId。
     *
     * @param userId      已存在的 userId
     * @param mappedZoneId 该映射记录里的区号（{@code Account2Zone.ZoneId}）
     * @param unitZoneIds 本次登录的合服单元包含的全部区号
     * @return 原 userId（确认通过）
     * @throws IllegalStateException userId 不是十进制区号编码、前缀与映射区号不一致、或区号不属于本单元
     */
    static long confirmExisting(long userId, int mappedZoneId, Collection<Integer> unitZoneIds) {
        Objects.requireNonNull(unitZoneIds, "unitZoneIds");
        int prefix;
        try {
            prefix = ZoneUserIdCodec.originZoneIdOf(userId);
        } catch (IllegalArgumentException legacyOrCorrupt) {
            throw new IllegalStateException("<UserIdZoneConfirmation> 账号在该单元已有 userId=" + userId
                    + "，但它不是「原始区号 * 10_000_000 + 序号」编码（mappedZoneId=" + mappedZoneId
                    + "）。这是旧模型的号，必须迁移（重新建号或按区号重写 id），"
                    + "不能直接复用 —— 否则登录会在区服归属校验处失败", legacyOrCorrupt);
        }
        if (prefix != mappedZoneId) {
            throw new IllegalStateException("<UserIdZoneConfirmation> userId=" + userId + " 的区号前缀=" + prefix
                    + " 与 Account2Zone 记录的区号=" + mappedZoneId + " 不一致："
                    + "两条记录指向不同的原始区，必须人工核对（不要按任意一边继续）");
        }
        if (!unitZoneIds.contains(Integer.valueOf(prefix))) {
            throw new IllegalStateException("<UserIdZoneConfirmation> userId=" + userId + " 的原始区号=" + prefix
                    + " 不属于本次登录的合服单元（单元区号=" + unitZoneIds + "）："
                    + "要么是账号映射挂错了单元，要么是区服配置漏了老区");
        }
        return userId;
    }

    /**
     * 首次登录时确认「新号用哪个原始区号」。
     *
     * @param requestedZoneId 本次登录解析出的区服 id（请求里的 zoneId 经 {@code ZoneService} 解析）
     * @param unitZoneIds     本次登录的合服单元包含的全部区号
     * @return 用于 {@code ZoneUserIdAllocator.nextUserId(...)} 的原始区号
     * @throws IllegalStateException 该区号不属于本单元
     */
    static int confirmCreationZone(int requestedZoneId, Collection<Integer> unitZoneIds) {
        Objects.requireNonNull(unitZoneIds, "unitZoneIds");
        if (!unitZoneIds.contains(Integer.valueOf(requestedZoneId))) {
            throw new IllegalStateException("<UserIdZoneConfirmation> 准备在 zoneId=" + requestedZoneId
                    + " 建号，但它不属于本次登录的合服单元（单元区号=" + unitZoneIds + "）："
                    + "请求的区服与解析出的单元对不上，拒绝建号（否则新号会落到别的单元的库）");
        }
        return requestedZoneId;
    }
}
