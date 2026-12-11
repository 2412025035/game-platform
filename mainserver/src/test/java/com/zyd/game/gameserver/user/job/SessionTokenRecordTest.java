package com.zyd.game.gameserver.user.job;

import java.util.Optional;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@code st_{token}} 值的解析：格式是登录网关与游戏服之间的跨进程契约。
 *
 * <p>重点断言「非法值一律为空」：登录链路把空当成会话无效（{@code SESSION_WRONG}），
 * 绝不能因为一段坏数据而抛异常或解析出 0 号用户。
 */
public class SessionTokenRecordTest {

    @Test
    public void parsesWellFormedValue() {
        Optional<SessionTokenRecord> record = SessionTokenRecord.parse("1001|2002|10.0.0.1|7|1765400000000");
        assertTrue(record.isPresent());
        assertEquals(1001L, record.get().userId());
        assertEquals(2002L, record.get().accountId());
        assertEquals("10.0.0.1", record.get().ip());
        assertEquals(7, record.get().zoneId());
        assertEquals(1765400000000L, record.get().createTimeMs());
    }

    @Test
    public void emptyIpStillParses() {
        assertEquals(1001L, SessionTokenRecord.parse("1001|2002||7|1").orElseThrow().userId());
    }

    @Test
    public void rejectsNullBlankAndWrongSegmentCount() {
        assertTrue(SessionTokenRecord.parse(null).isEmpty());
        assertTrue(SessionTokenRecord.parse("   ").isEmpty());
        assertTrue(SessionTokenRecord.parse("1001|2002|10.0.0.1|7").isEmpty());
        assertTrue(SessionTokenRecord.parse("1001|2002|10.0.0.1|7|1|extra").isEmpty());
    }

    @Test
    public void rejectsNonNumericFields() {
        assertTrue(SessionTokenRecord.parse("abc|2002|ip|7|1").isEmpty());
        assertTrue(SessionTokenRecord.parse("1001|2002|ip|x|1").isEmpty());
        assertTrue(SessionTokenRecord.parse("1001|2002|ip|7|y").isEmpty());
    }

    @Test
    public void rejectsNonPositiveUserId() {
        assertTrue("0 号用户不能进登录流程", SessionTokenRecord.parse("0|2002|ip|7|1").isEmpty());
        assertTrue(SessionTokenRecord.parse("-5|2002|ip|7|1").isEmpty());
    }
}
