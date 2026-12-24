package com.zyd.game.misc.mail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;

public class MailIdsTest {

    private static final long USER = 7011L;

    private Jdbc jdbc;

    @Before
    public void setUp() {
        jdbc = MailTestDatabase.open("platform_test_mail_ids");
        jdbc.update("DELETE FROM user_mail WHERE UserId=?", USER);
        jdbc.update("DELETE FROM user_mail_seq WHERE UserId=?", USER);
    }

    @Test
    public void concurrentAllocationIsUnique() throws Exception {
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Long> ids = Collections.synchronizedList(new ArrayList<>());
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread thread = new Thread(() -> {
                try {
                    start.await();
                    for (int n = 0; n < 10; n++) {
                        ids.add(MailIds.next(jdbc, USER));
                    }
                } catch (Throwable e) {
                    failures.add(e);
                }
            });
            workers.add(thread);
            thread.start();
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join();
        }
        assertTrue(failures.toString(), failures.isEmpty());
        assertEquals(80, ids.stream().distinct().count());
    }

    @Test
    public void deletingHighestMailDoesNotRewindSequence() {
        long first = MailIds.next(jdbc, USER);
        MailDraft draft = new MailDraft(USER, MailType.SYSTEM, "t", "", List.of(), "op",
                "GM_GRANT", 1_700_000_000_000L, 1_800_000_000_000L);
        jdbc.update("INSERT INTO user_mail(MailId,UserId,MailType,Title,Body,Operator,Reason,"
                + "CreatedAtMs,ExpireAtMs) VALUES(?,?,?,?,?,?,?,?,?)",
                first, USER, "SYSTEM", "t", "", "op", "GM_GRANT",
                draft.createdAtMs(), draft.expireAtMs());
        jdbc.update("DELETE FROM user_mail WHERE UserId=? AND MailId=?", USER, first);

        long second = MailIds.next(jdbc, USER);
        assertTrue("删除最大邮件后序号不得回退：first=" + first + " second=" + second,
                second > first);
    }

    @Test
    public void firstAllocationStartsAfterExistingMaxMailId() {
        insertMail(3);
        insertMail(7);

        long allocated = MailIds.next(jdbc, USER);

        assertEquals("首次发号必须从现有 MAX(MailId)+1 开始", 8L, allocated);
    }

    @Test
    public void existingSequenceRowIsNeverLowered() {
        jdbc.update("INSERT INTO user_mail_seq(UserId, NextMailId) VALUES(?, ?)", USER, 50L);
        insertMail(7);

        long allocated = MailIds.next(jdbc, USER);

        assertEquals("已有 user_mail_seq 只能前进，不得被 MAX(MailId)+1 覆盖", 50L, allocated);
        assertEquals(51L, jdbc.queryLong("SELECT NextMailId FROM user_mail_seq WHERE UserId=?", USER)
                .orElseThrow());
    }

    private void insertMail(long mailId) {
        jdbc.update("INSERT INTO user_mail(MailId,UserId,MailType,Title,Body,Operator,Reason,"
                + "CreatedAtMs,ExpireAtMs) VALUES(?,?,?,?,?,?,?,?,?)",
                mailId, USER, "SYSTEM", "t", "", "op", "GM_GRANT",
                1_700_000_000_000L, 1_800_000_000_000L);
    }
}
