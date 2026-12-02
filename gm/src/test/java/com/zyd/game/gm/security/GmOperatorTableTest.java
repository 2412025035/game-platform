package com.zyd.game.gm.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 操作员表的每条拒绝路径。
 *
 * <p>这些分支的后果都是「进程起不来」，所以它们只会出现在某人的启动日志里 ——
 * 消息必须自己说清楚缺什么、怎么修，否则下一个人看到 {@code IllegalStateException}
 * 只能去读源码。这里的断言就钉在消息里那几个关键片段上。
 */
class GmOperatorTableTest {

    private static final String BCRYPT = "{bcrypt}$2a$10$abcdefghijklmnopqrstuv";

    @Test
    void refusesEmptyTable() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> GmOperatorTable.from(new GmSecurityProperties(List.of(), GmSecurityProperties.Cors.NONE)));

        assertTrue(error.getMessage().contains("gm.security.operators"),
                "消息里必须点名配置键，实际：" + error.getMessage());
    }

    @Test
    void refusesNullProperties() {
        assertThrows(IllegalStateException.class, () -> GmOperatorTable.from(null));
    }

    @Test
    void refusesDuplicateUsername() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> GmOperatorTable.from(table(operator("ops", BCRYPT, "GM_VIEWER"),
                        operator("ops", BCRYPT, "GM_VIEWER"))));

        assertTrue(error.getMessage().contains("重复"), "实际：" + error.getMessage());
    }

    @Test
    void refusesPlaintextPassword() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> GmOperatorTable.from(table(operator("ops", "plain-text", "GM_VIEWER"))));

        assertTrue(error.getMessage().contains("{bcrypt}"),
                "消息里要给出生成摘要的办法，实际：" + error.getMessage());
    }

    @Test
    void refusesNoopPassword() {
        // {noop} 能被框架正常校验，从外观上又「像编码过的」，是最危险的一种配错。
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> GmOperatorTable.from(table(operator("ops", "{noop}plain", "GM_VIEWER"))));

        assertTrue(error.getMessage().contains("{noop}"), "实际：" + error.getMessage());
    }

    @Test
    void refusesEmptyRoles() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> GmOperatorTable.from(table(operator("ops", BCRYPT, new String[0]))));

        assertTrue(error.getMessage().contains("roles"), "实际：" + error.getMessage());
    }

    @Test
    void refusesRoleWithFrameworkPrefix() {
        // 框架会再补一个 ROLE_ 前缀：写 ROLE_X 实际得到 ROLE_ROLE_X，鉴权必然不通过。
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> GmOperatorTable.from(table(operator("ops", BCRYPT, "ROLE_GM_VIEWER"))));

        assertTrue(error.getMessage().contains("ROLE_"), "实际：" + error.getMessage());
    }

    @Test
    void refusesMoreOperatorsThanTheInMemoryTableCanCarry() {
        List<GmSecurityProperties.Operator> many = new ArrayList<>();
        for (int i = 0; i <= GmSecurityProperties.MAX_OPERATORS; i++) {
            many.add(operator("ops" + i, BCRYPT, "GM_VIEWER"));
        }

        assertThrows(IllegalStateException.class,
                () -> GmOperatorTable.from(new GmSecurityProperties(many, GmSecurityProperties.Cors.NONE)));
    }

    @Test
    void keepsUsableTable() {
        GmOperatorTable table = GmOperatorTable.from(table(
                operator("viewer", BCRYPT, "GM_VIEWER"),
                operator("operator", BCRYPT, "GM_OPERATOR")));

        assertEquals(2, table.users().size());
        assertEquals(List.of("GM_OPERATOR", "GM_VIEWER"), List.copyOf(table.roles()).stream().sorted().toList());
        // 角色必须落成 ROLE_ 前缀的 authority，否则 hasRole 匹配不上。
        assertTrue(table.users().get(0).getAuthorities().stream()
                        .anyMatch(authority -> authority.getAuthority().equals("ROLE_GM_VIEWER")),
                "GM_VIEWER 应映射成 ROLE_GM_VIEWER，实际：" + table.users().get(0).getAuthorities());
    }

    private static GmSecurityProperties table(GmSecurityProperties.Operator... operators) {
        return new GmSecurityProperties(List.of(operators), GmSecurityProperties.Cors.NONE);
    }

    private static GmSecurityProperties.Operator operator(String username, String password, String... roles) {
        return new GmSecurityProperties.Operator(username, password, List.of(roles), null);
    }
}
