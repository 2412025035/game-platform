package com.zyd.game.loginserver.audit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 脱敏：只能出现类型与长度，绝不能出现原值。
 */
class RedactionTest {

    private static final String SECRET = "AbCdEfGhIjKlMnOpQrStUv";
    private static final String ID_CARD = "110101199001011234";
    private static final String NAME = "张三丰";

    @Test
    void tokenKeepsOnlyLength() {
        String redacted = Redaction.token(SECRET);
        assertFalse(redacted.contains(SECRET));
        assertEquals("token(len=22)", redacted);
    }

    @Test
    void idCardKeepsNoDigits() {
        String redacted = Redaction.idCard(ID_CARD);
        assertFalse(redacted.contains(ID_CARD));
        for (int i = 0; i + 4 <= ID_CARD.length(); i++) {
            assertFalse(redacted.contains(ID_CARD.substring(i, i + 4)),
                    "脱敏后的身份证不能含原号码的任何 4 位片段：" + ID_CARD.substring(i, i + 4));
        }
        assertEquals("idCard(len=18)", redacted);
    }

    @Test
    void nameKeepsOnlyLength() {
        String redacted = Redaction.name(NAME);
        assertFalse(redacted.contains(NAME));
        assertEquals("name(len=3)", redacted);
    }

    @Test
    void emptyValuesAreExplicit() {
        assertEquals("token(empty)", Redaction.token(""));
        assertEquals("token(empty)", Redaction.token(null));
        assertEquals("name(empty)", Redaction.name(null));
    }
}
