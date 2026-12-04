package com.zyd.game.sql.console;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** {@link SqlConsoleService} 的编排：自动连接、历史、导出。 */
public class SqlConsoleServiceTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private FakeSqlSessions sessions;
    private SqlConsoleService service;
    private ConnectionProfile profile;

    @Before
    public void setUp() {
        Path state = folder.getRoot().toPath();
        sessions = new FakeSqlSessions();
        service = new SqlConsoleService(
                new ProfileStore(state.resolve("profiles.json")),
                new HistoryStore(state.resolve("history.json")),
                new ResultIndex(),
                sessions,
                new OpsDdlService(),
                1000,
                30);
        ConnectionProfile incoming = new ConnectionProfile();
        incoming.setName("本地");
        incoming.setUrl("jdbc:mariadb://127.0.0.1:3306/testdb");
        incoming.setUser("u");
        incoming.setPassword("p");
        profile = service.saveProfile(incoming);
    }

    @Test
    public void executeAutoConnectsAndRecordsHistory() {
        ExecutionReport report = service.execute(profile.getId(), "select 1");

        assertEquals(1, sessions.connectCount);
        assertTrue(report.ok());
        assertEquals("testdb", report.database());
        assertEquals(1, report.statements().size());
        assertEquals("r1", report.resultId());
        assertEquals(1, service.history().size());
        assertEquals("select 1", service.history().get(0).getSql());
        assertEquals(true, service.history().get(0).isOk());
    }

    @Test
    public void secondExecuteReusesConnection() {
        service.execute(profile.getId(), "select 1");
        service.execute(profile.getId(), "select 2");
        assertEquals(1, sessions.connectCount);
        assertEquals(2, service.history().size());
        assertEquals("select 2", service.history().get(0).getSql());
    }

    @Test
    public void exportStreamsAllRowsFromQuery() throws Exception {
        sessions.exportRows = List.of(List.of("1"), List.of("2"), List.of("3"));
        ExecutionReport report = service.execute(profile.getId(), "select 1");

        StringBuilder csv = new StringBuilder();
        service.exportTo(report.resultId(), 0, csv::append);

        String text = csv.toString();
        assertTrue(text.startsWith("\uFEFF"));
        assertTrue(text.contains("v\r\n"));
        // 导出走 stream（全部行），不是页面预览的那 1 行。
        assertTrue(text.contains("1\r\n"));
        assertTrue(text.contains("2\r\n"));
        assertTrue(text.contains("3\r\n"));
        assertEquals("select 1", sessions.streamedSql.get(0));
    }

    @Test
    public void exportRejectsUpdateResult() throws Exception {
        sessions.next = new SqlSessions.Execution(
                List.of(new StatementResult(0, "update t set a=1", 1, null, null, 3, false, null)),
                "testdb", 2, -1, null);
        ExecutionReport report = service.execute(profile.getId(), "update t set a=1");
        try {
            service.exportTo(report.resultId(), 0, chunk -> {
            });
            fail("更新结果没有可导出的表格");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("没有查询结果"));
        }
    }

    @Test
    public void exportUnknownResultIdIsRejected() throws Exception {
        try {
            service.exportTo("r999", 0, chunk -> {
            });
            fail("过期编号应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("过期"));
        }
    }

    @Test
    public void exportAutoReconnectsAfterDisconnect() throws Exception {
        ExecutionReport report = service.execute(profile.getId(), "select 1");
        service.disconnect(profile.getId());
        int before = sessions.connectCount;

        service.exportTo(report.resultId(), 0, chunk -> {
        });

        assertEquals(before + 1, sessions.connectCount);
    }

    @Test
    public void emptySqlIsRejected() {
        try {
            service.execute(profile.getId(), "   ");
            fail("空 SQL 应当被拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("SQL"));
        }
    }

    @Test
    public void saveProfileDropsOldSession() {
        service.execute(profile.getId(), "select 1");
        assertTrue(service.isConnected(profile.getId()));

        ConnectionProfile update = profile.copy();
        update.setUrl("jdbc:mariadb://127.0.0.1:3306/other");
        service.saveProfile(update);

        assertFalse(service.isConnected(profile.getId()));
    }

    @Test
    public void historyErrorIsRecordedOnFailure() {
        sessions.next = new SqlSessions.Execution(
                List.of(new StatementResult(0, "bad sql", 1, null, null, -1, false, "语法错误")),
                "testdb", 2, 0, "语法错误");
        ExecutionReport report = service.execute(profile.getId(), "bad sql");
        assertFalse(report.ok());
        assertEquals(0, report.failedIndex());
        assertFalse(service.history().get(0).isOk());
        assertEquals("语法错误", service.history().get(0).getError());
        assertTrue(service.history().get(0).getSummary().contains("失败"));
    }
}
