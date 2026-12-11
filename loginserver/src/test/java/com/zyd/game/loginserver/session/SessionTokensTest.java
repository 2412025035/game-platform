package com.zyd.game.loginserver.session;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话 token 的守卫：长度 / 字符集 / 唯一性 / 常量时间比较。
 *
 * <p>这些是「P0 冻结项」的可断言部分；随机性本身不测（那要靠统计），
 * 但「同一实例连续生成不重复」能抓住「忘了 nextBytes」这类错误。
 */
class SessionTokensTest {

    @Test
    void tokenIsUrlSafeAndLongEnough() {
        String token = new SessionTokens().newToken();
        assertEquals(22, token.length(), "16 字节的 Base64Url 无 padding 是 22 字符");
        assertTrue(token.matches("[A-Za-z0-9_-]+"), "必须是 URL 安全字符，实际：" + token);
    }

    @Test
    void tokensDiffer() {
        SessionTokens tokens = new SessionTokens();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            assertTrue(seen.add(tokens.newToken()), "第 " + i + " 个 token 重复");
        }
    }

    @Test
    void constantTimeEqualsMatchesEqualsSemantics() {
        assertTrue(SessionTokens.constantTimeEquals("abc", "abc"));
        assertFalse(SessionTokens.constantTimeEquals("abc", "abd"));
        assertFalse(SessionTokens.constantTimeEquals("abc", "ab"));
        assertFalse(SessionTokens.constantTimeEquals(null, "abc"));
        assertFalse(SessionTokens.constantTimeEquals("abc", null));
    }
}
