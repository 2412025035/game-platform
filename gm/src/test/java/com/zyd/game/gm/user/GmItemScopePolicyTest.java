package com.zyd.game.gm.user;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.zyd.game.gm.security.GmOperatorTable;
import com.zyd.game.gm.security.GmSecurityProperties;

/**
 * {@link GmItemScopePolicy} 的白名单语义：纯函数，不需要 Spring 上下文、不需要库。
 *
 * <h2>为什么这几条值得单独测</h2>
 * 「越权」是本仓库最容易写错的一类判断：漏判的后果是<b>不该发的东西发出去了</b>，
 * 而它不会抛异常、不会报错，只会在事后对账时被发现。所以每条分支都要有断言：
 * <ul>
 *   <li>没配 scope → 不限（这必须被显式钉住：默认不限制是<b>有意的取舍</b>，不是漏判）；</li>
 *   <li>只配种类 / 只配 defineId / 只配区服 → 各自独立生效；</li>
 *   <li>多项请求里<b>只要有一项越权</b>就整体拒绝（部分放行会让「发了一半」成为可能）；</li>
 *   <li>不认识的操作员名 → 不限（它不该出现在这里：调用方先经过认证；放宽是为了不让
 *       「认证之后改名」这类无关问题变成越权拒绝）。</li>
 * </ul>
 *
 * <h2>区服维度（2026-12-11 裁决）</h2>
 * 「某些操作员只能管某些区服」是真实需求。判定用的是玩家 id 的十进制前缀
 * （{@code userId = originZoneId * 10_000_000 + seq}，见 {@code misc.zone.ZoneUserIdCodec}），
 * 所以这里同时钉住两条边界：<b>跨区必须拒</b>，<b>解不出区号的 id 也必须拒</b> ——
 * 后者若默认放行，等于给了一个「构造一个怪 id 就绕过白名单」的口子。
 */
class GmItemScopePolicyTest {

    private static final String BCRYPT = "{bcrypt}$2a$10$placeholder";

    /** 7 服第 123 号玩家（{@code 7 * 10_000_000 + 123}）。 */
    private static final long ZONE_7_USER = 70_000_123L;

    /** 8 服第 123 号玩家。 */
    private static final long ZONE_8_USER = 80_000_123L;

    private static GmItemScopePolicy policy(GmSecurityProperties.ItemScope scope) {
        return new GmItemScopePolicy(GmOperatorTable.from(new GmSecurityProperties(
                List.of(new GmSecurityProperties.Operator("alice", BCRYPT, List.of("GM_OPERATOR"), scope)),
                GmSecurityProperties.Cors.NONE)));
    }

    private static GmItemCommand.Row row(String type, int defineId) {
        return new GmItemCommand.Row(type, defineId, 1L);
    }

    @Test
    void noScopeMeansUnrestricted() {
        GmItemScopePolicy policy = policy(null);

        assertTrue(policy.isUnrestricted("alice"));
        assertDoesNotThrow(() -> policy.check("alice", ZONE_7_USER,
                List.of(row("currency", 1), row("prop", 9999))));
    }

    @Test
    void emptyScopeMeansUnrestricted() {
        // 显式配了三个空数组，与「不配」等价 —— 这条防的是「空集合被当成『什么都不允许』」
        // 那种理解，它会让升级后所有人突然发不出东西。
        GmItemScopePolicy policy = policy(new GmSecurityProperties.ItemScope(List.of(), List.of(), List.of()));

        assertTrue(policy.isUnrestricted("alice"));
        assertDoesNotThrow(() -> policy.check("alice", ZONE_7_USER, List.of(row("currency", 1))));
    }

    @Test
    void itemTypeWhitelistIsEnforced() {
        GmItemScopePolicy policy = policy(
                new GmSecurityProperties.ItemScope(List.of("prop"), List.of(), List.of()));

        assertDoesNotThrow(() -> policy.check("alice", ZONE_7_USER, List.of(row("prop", 1))));
        GmItemScopeException error = assertThrows(GmItemScopeException.class,
                () -> policy.check("alice", ZONE_7_USER, List.of(row("currency", 1))));
        assertEquals(GmItemScopePolicy.REASON_DENIED, error.reasonCode());
        assertTrue(error.getMessage().contains("currency"), "消息要点名被拒的种类：" + error.getMessage());
    }

    @Test
    void defineIdWhitelistIsEnforced() {
        GmItemScopePolicy policy = policy(
                new GmSecurityProperties.ItemScope(List.of(), List.of(9001), List.of()));

        assertDoesNotThrow(() -> policy.check("alice", ZONE_7_USER, List.of(row("prop", 9001))));
        GmItemScopeException error = assertThrows(GmItemScopeException.class,
                () -> policy.check("alice", ZONE_7_USER, List.of(row("prop", 9002))));
        assertTrue(error.getMessage().contains("9002") && error.getMessage().contains("9001"),
                "消息要点名被拒的 id 与允许范围：" + error.getMessage());
    }

    @Test
    void oneBadRowRejectsTheWholeRequest() {
        GmItemScopePolicy policy = policy(
                new GmSecurityProperties.ItemScope(List.of("prop"), List.of(9001), List.of()));

        // 第一项合法、第二项越权 —— 不能「放行前半部分」。
        assertThrows(GmItemScopeException.class,
                () -> policy.check("alice", ZONE_7_USER, List.of(row("prop", 9001), row("prop", 9002))));
    }

    @Test
    void unknownOperatorIsTreatedAsUnrestricted() {
        // 调用方先经过认证；这里放宽是为了不让「认证之后改名」这类无关问题变成越权拒绝。
        GmItemScopePolicy policy = policy(
                new GmSecurityProperties.ItemScope(List.of("prop"), List.of(), List.of()));

        assertTrue(policy.isUnrestricted("bob"));
        assertDoesNotThrow(() -> policy.check("bob", ZONE_7_USER, List.of(row("currency", 1))));
    }

    @Test
    void zoneWhitelistIsEnforced() {
        GmItemScopePolicy policy = policy(
                new GmSecurityProperties.ItemScope(List.of(), List.of(), List.of(7)));

        assertFalse(policy.isUnrestricted("alice"), "只配了区服也意味着范围受限");
        assertDoesNotThrow(() -> policy.check("alice", ZONE_7_USER, List.of(row("prop", 1))));
        GmItemScopeException error = assertThrows(GmItemScopeException.class,
                () -> policy.check("alice", ZONE_8_USER, List.of(row("prop", 1))));
        assertEquals(GmItemScopePolicy.REASON_DENIED, error.reasonCode());
        assertTrue(error.getMessage().contains("8") && error.getMessage().contains("7"),
                "消息要点名目标区服与允许范围：" + error.getMessage());
    }

    @Test
    void zoneOnlyScopeDoesNotRestrictItems() {
        // 只配区服 = 「这些区的任何物品都能发」。若把它当成「种类空 = 什么都不允许」，
        // 配了区服的操作员会突然什么都发不出 —— 那是与配置意图相反的静默失败。
        GmItemScopePolicy policy = policy(
                new GmSecurityProperties.ItemScope(List.of(), List.of(), List.of(7)));

        assertDoesNotThrow(() -> policy.check("alice", ZONE_7_USER,
                List.of(row("currency", 1), row("prop", 9001))));
    }

    @Test
    void undecodableUserIdIsDeniedWhenZonesAreRestricted() {
        GmItemScopePolicy policy = policy(
                new GmSecurityProperties.ItemScope(List.of(), List.of(), List.of(7)));

        // 7 不是合法编码（解出的区号是 0）。默认放行等于给了一个绕过白名单的口子。
        GmItemScopeException error = assertThrows(GmItemScopeException.class,
                () -> policy.check("alice", 7L, List.of(row("prop", 1))));
        assertEquals(GmItemScopePolicy.REASON_DENIED, error.reasonCode());
        assertTrue(error.getMessage().contains("7"), "消息要点名那个 id：" + error.getMessage());
    }

    @Test
    void unrestrictedZonesDoNotDecodeUserId() {
        // 没配区服就不该因为「id 解不出区号」而拒绝：老部署（只配种类）必须完全不受影响。
        GmItemScopePolicy policy = policy(
                new GmSecurityProperties.ItemScope(List.of("prop"), List.of(), List.of()));

        assertDoesNotThrow(() -> policy.check("alice", 7L, List.of(row("prop", 1))));
    }
}