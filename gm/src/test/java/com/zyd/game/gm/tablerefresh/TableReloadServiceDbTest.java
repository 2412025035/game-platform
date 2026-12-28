package com.zyd.game.gm.tablerefresh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.zyd.game.gm.GmTestDatabase;
import com.zyd.game.jdbc.Jdbc;

/**
 * <b>读表刷库的真库端到端</b>：两张列结构完全不同的表，各自整表替换。
 *
 * <h2>为什么必须连真库</h2>
 * 这个功能的核心是「按目标表的<b>真实列</b>写入」：列名大小写、类型转换、保留字反引号、
 * {@code DELETE} 的受影响行数、批量 {@code INSERT} 的占位符个数 ——
 * 这些只有真驱动能回答。假库（H2 之类）在 {@code information_schema} 的形状上也不一样。
 *
 * <h2>夹具</h2>
 * 统一走 {@link GmTestDatabase}（显式属性或 {@code -Preal-db-tests}）；
 * 用例自建 {@code platform_test_tablerefresh} 库，并建两张结构不同的表；
 * {@code table_reload_log} 用平台表的建表脚本在同一库里建。缺省时整类跳过。
 */
class TableReloadServiceDbTest {

    private static final String SCHEMA_SCRIPT = "11-platform_config.schema.sql";

    private static final String DATABASE = "platform_test_tablerefresh";

    private static final String ENV = "dev";

    private static Jdbc jdbc;

    private static TableReloadService service;

    @BeforeAll
    static void openDatabase() throws IOException {
        jdbc = openFixtureDatabase();
        createTargetTables(jdbc);
        GmTableReloadProperties properties = new GmTableReloadProperties(
                true, null, List.of("activity_a_param", "activity_b_param"), 1024L * 1024);
        // 记录表与数据表在同一个夹具库里，所以两个连接都指它（生产上分别是平台库与业务库）。
        service = new TableReloadService(jdbc, jdbc, properties, ENV);
    }

    @BeforeEach
    void cleanTables() {
        jdbc.update("DELETE FROM activity_a_param");
        jdbc.update("DELETE FROM activity_b_param");
        jdbc.update("DELETE FROM table_reload_log");
    }

    @Test
    void dryRunValidatesAndPlansWithoutWriting() throws IOException {
        jdbc.update("INSERT INTO activity_a_param (Id, ParamValue, Note) VALUES (1, 'old', 'x')");

        TableReloadService.ReloadResult result = service.reload("alice",
                List.of(file("activity_a_param.json", """
                        [{"Id": 2, "ParamValue": "new"}]
                        """)), "", true);

        assertFalse(result.applied());
        assertEquals(1, result.plans().size());
        assertEquals(1, result.plans().get(0).rowsToWrite());
        assertEquals(1, result.plans().get(0).rowsToDelete(), "整表替换要告诉人「会删掉几行」");
        assertEquals(1, count("activity_a_param"), "试运行不能动数据");
        assertEquals(0, count("table_reload_log"));
    }

    @Test
    void replaceSwapsTheWholeTableAndLogsIt() throws IOException {
        jdbc.update("INSERT INTO activity_a_param (Id, ParamValue, Note) VALUES (1, 'old', 'x')");

        TableReloadService.ReloadResult result = service.reload("alice",
                List.of(file("activity_a_param.json", """
                        [{"Id": 7, "ParamValue": "new", "Note": "a"},
                         {"Id": 8, "ParamValue": "new2", "Note": null}]
                        """)), "活动改版", false);

        assertTrue(result.applied());
        assertEquals(1, result.okCount());
        assertEquals(2, result.outcomes().get(0).rowsWritten());
        assertEquals(1, result.outcomes().get(0).rowsDeleted(), "旧的那一行要被删掉");
        assertEquals(2, count("activity_a_param"), "整表替换：只剩文件里的两行");
        assertEquals("new", value("activity_a_param", "ParamValue", 7));
        assertEquals(1, count("table_reload_log"), "每张表一条记录");

        List<Object[]> log = jdbc.query(
                "SELECT TargetTable, RowsWritten, RowsDeleted, Operator, Reason FROM table_reload_log",
                rs -> new Object[] {rs.getString(1), rs.getInt(2), rs.getInt(3),
                        rs.getString(4), rs.getString(5)});
        assertEquals("activity_a_param", log.get(0)[0]);
        assertEquals(2, log.get(0)[1]);
        assertEquals(1, log.get(0)[2]);
        assertEquals("alice", log.get(0)[3]);
        assertEquals("活动改版", log.get(0)[4]);
    }

    @Test
    void twoTablesWithDifferentColumnCountsInOneUpload() throws IOException {
        // 这正是用户的场景：一个活动多张表，每张表字段数不同。
        TableReloadService.ReloadResult result = service.reload("alice", List.of(
                file("activity_a_param.json", "[{\"Id\": 1, \"ParamValue\": \"v\"}]"),
                file("activity_b_param.json", """
                        [{"Id": 1, "OpenCost": 100, "MaxLevel": 80, "DropRate": 0.05, "Enabled": true}]
                        """)), "", false);

        assertEquals(2, result.okCount(), "两张表都要刷成功：" + result.outcomes());
        assertEquals(1, count("activity_a_param"));
        assertEquals(1, count("activity_b_param"));
        assertEquals(100, jdbc.query("SELECT OpenCost FROM activity_b_param",
                rs -> rs.getInt(1)).get(0).intValue());
        assertEquals(1, jdbc.query("SELECT Enabled FROM activity_b_param",
                rs -> rs.getInt(1)).get(0).intValue(), "true 落成 1");
        assertEquals(2, count("table_reload_log"), "两张表两条记录");
    }

    @Test
    void tableNotInWhitelistIsRejectedBeforeAnyWrite() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.reload("alice", List.of(
                        file("activity_a_param.json", "[{\"Id\": 1, \"ParamValue\": \"v\"}]"),
                        file("player_item.json", "[{\"Id\": 1}]")), "", false));

        assertTrue(e.getMessage().contains("player_item"), e.getMessage());
        assertTrue(e.getMessage().contains("白名单"), e.getMessage());
        assertEquals(0, count("activity_a_param"), "整体拒绝：一张表都不许刷");
        assertEquals(0, count("table_reload_log"));
    }

    @Test
    void unknownColumnFailsBeforeAnyWrite() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.reload("alice", List.of(
                        file("activity_a_param.json", "[{\"Id\": 1, \"NoSuchColumn\": \"v\"}]")), "", false));

        assertTrue(e.getMessage().contains("NoSuchColumn"), e.getMessage());
        assertEquals(0, count("activity_a_param"));
    }

    @Test
    void missingRequiredColumnFailsBeforeAnyWrite() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.reload("alice", List.of(
                        file("activity_a_param.json", "[{\"Id\": 1}]")), "", false));

        assertTrue(e.getMessage().contains("ParamValue"), e.getMessage());
        assertEquals(0, count("activity_a_param"));
    }

    @Test
    void emptyFileEmptiesTheTable() throws IOException {
        // 空数组是合法输入：它表达的正是「这张表现在应该没有行」。
        jdbc.update("INSERT INTO activity_a_param (Id, ParamValue) VALUES (1, 'old')");

        TableReloadService.ReloadResult result = service.reload("alice", List.of(
                file("activity_a_param.json", "[]")), "清空", false);

        assertEquals(1, result.okCount(), "空数组不该被当成错误：" + result.outcomes());
        assertEquals(0, count("activity_a_param"));
    }

    // ================= 夹具 =================

    private static TableReloadService.UploadedFile file(String name, String content) {
        return new TableReloadService.UploadedFile(name, content.getBytes(StandardCharsets.UTF_8));
    }

    private static int count(String table) {
        return jdbc.query("SELECT COUNT(*) AS C FROM " + table, rs -> rs.getInt("C")).get(0);
    }

    private static Object value(String table, String column, int id) {
        return jdbc.query("SELECT " + column + " FROM " + table + " WHERE Id = ?",
                rs -> rs.getObject(1), id).get(0);
    }

    private static void createTargetTables(Jdbc jdbc) {
        jdbc.update("CREATE TABLE IF NOT EXISTS activity_a_param ("
                + " Id BIGINT NOT NULL,"
                + " ParamValue VARCHAR(128) NOT NULL,"
                + " Note VARCHAR(255) NULL,"
                + " PRIMARY KEY (Id)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        // 三列数值 + 一列布尔 + 一列可空：与 activity_a_param 的列数、类型都不同。
        jdbc.update("CREATE TABLE IF NOT EXISTS activity_b_param ("
                + " Id BIGINT NOT NULL,"
                + " OpenCost INT NOT NULL DEFAULT 0,"
                + " MaxLevel INT NOT NULL DEFAULT 0,"
                + " DropRate DECIMAL(10,4) NOT NULL DEFAULT 0,"
                + " Enabled TINYINT NOT NULL DEFAULT 1,"
                + " Memo VARCHAR(255) NULL,"
                + " PRIMARY KEY (Id)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    private static Jdbc openFixtureDatabase() {
        return GmTestDatabase.open(DATABASE, SCHEMA_SCRIPT);
    }
}
