package com.zyd.game.misc.config.jsonl;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.zyd.game.config.schema.ConfigProblem;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link JsonlReader} 的用例：读取 + 业务校验同一趟、失败一次报全、主键索引。
 *
 * <p>这里<b>刻意不用描述符</b>：读侧不按公共 schema 做通用检查（那是写侧的职责），
 * 所以用例里的「业务约束」全部写在 {@link JsonlTable#fromJson} 里 ——
 * 它读什么字段就是在校验什么。
 */
public class JsonlReaderTest {

    private Path dir;

    @Before
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("jsonl-reader");
    }

    @After
    public void cleanup() throws IOException {
        if (dir == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private record Prop(int id, String name) {
    }

    /** 读 + 业务校验一体：缺 id、id 非正数、名字为空都在这里抛。 */
    private static final JsonlTable<Prop> PROPS = new JsonlTable<>() {
        @Override
        public String tableName() {
            return "prop";
        }

        @Override
        public Prop fromJson(JsonObject row) {
            JsonElement idElement = row.get("id");
            if (idElement == null || idElement.isJsonNull()) {
                throw new ConfigRowException("编号", null, "缺少字段「编号」");
            }
            int id;
            try {
                id = idElement.getAsInt();
            } catch (RuntimeException e) {
                throw new ConfigRowException("编号", idElement.toString(), "期望整数");
            }
            if (id <= 0) {
                throw new ConfigRowException("编号", String.valueOf(id), "必须是正整数");
            }
            JsonElement nameElement = row.get("name");
            String name = nameElement == null || nameElement.isJsonNull() ? "" : nameElement.getAsString();
            if (name.isEmpty()) {
                throw new ConfigRowException("名字", null, "名字不能为空");
            }
            return new Prop(id, name);
        }

        @Override
        public String keyOf(Prop row) {
            return Integer.toString(row.id());
        }
    };

    /** 不声明主键的表：不建索引，也不查重。 */
    private static final JsonlTable<Prop> NO_KEY = new JsonlTable<>() {
        @Override
        public String tableName() {
            return "prop";
        }

        @Override
        public Prop fromJson(JsonObject row) {
            return new Prop(row.get("id").getAsInt(), row.get("name").getAsString());
        }
    };

    private Path write(String name, String content) throws IOException {
        Path file = dir.resolve(name);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    public void 正常读取并按主键建索引() throws IOException {
        Path file = write("prop.jsonl", """
                {"id":2,"name":"乙"}
                {"id":1,"name":"甲","extra":"业务不读这个键"}
                """);

        LoadedTable<Prop> table = JsonlReader.read(file, PROPS);

        assertEquals("prop", table.tableName());
        assertEquals(2, table.size());
        assertEquals(2, table.rows().get(0).id());
        assertEquals("甲", table.get("1").name());
        assertNull(table.get("3"));
        assertNotNull(table.get("2"));
    }

    @Test
    public void 空行被跳过() throws IOException {
        Path file = write("prop.jsonl", """
                {"id":1,"name":"甲"}

                {"id":2,"name":"乙"}

                """);

        assertEquals(2, JsonlReader.read(file, PROPS).size());
    }

    @Test
    public void 业务校验失败带行号与列名() throws IOException {
        Path file = write("prop.jsonl", "{\"id\":1,\"name\":\"甲\"}\n{\"id\":-3,\"name\":\"乙\"}\n");

        try {
            JsonlReader.read(file, PROPS);
            fail("应当报错");
        } catch (ConfigLoadException e) {
            List<ConfigProblem> problems = e.problems();
            assertEquals(problems.toString(), 1, problems.size());
            ConfigProblem problem = problems.get(0);
            assertEquals(2, problem.row());
            assertEquals("编号", problem.column());
            assertEquals("-3", problem.value());
            assertTrue(problem.message(), problem.message().contains("必须是正整数"));
        }
    }

    @Test
    public void 未包装的运行时异常也带行号() throws IOException {
        // 业务代码忘了用 ConfigRowException 包装：NPE 也要能定位到行，不能是裸异常。
        Path file = write("prop.jsonl", "{\"name\":\"甲\"}\n");

        try {
            JsonlReader.read(file, NO_KEY);
            fail("应当报错");
        } catch (ConfigLoadException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("第 1 行") || e.problems().get(0).row() == 1);
            assertTrue(e.getMessage(), e.problems().get(0).message().contains("把这一行转成对象失败"));
        }
    }

    @Test
    public void 主键重复时报错并指出重复行() throws IOException {
        Path file = write("prop.jsonl", """
                {"id":1,"name":"甲"}
                {"id":1,"name":"乙"}
                """);

        try {
            JsonlReader.read(file, PROPS);
            fail("应当报错");
        } catch (ConfigLoadException e) {
            assertEquals(1, e.problems().size());
            assertEquals(2, e.problems().get(0).row());
            assertTrue(e.getMessage(), e.problems().get(0).message().contains("主键重复"));
        }
    }

    @Test
    public void 不声明主键时不建索引也不查重() throws IOException {
        Path file = write("prop.jsonl", """
                {"id":1,"name":"甲"}
                {"id":1,"name":"乙"}
                """);

        LoadedTable<Prop> table = JsonlReader.read(file, NO_KEY);

        assertEquals(2, table.size());
        assertTrue("没有声明主键就不该有索引", table.byKey().isEmpty());
    }

    @Test
    public void JSON语法错误时报错() throws IOException {
        Path file = write("prop.jsonl", "{\"id\":1,\"name\":\"甲\"\n");

        try {
            JsonlReader.read(file, PROPS);
            fail("应当报错");
        } catch (ConfigLoadException e) {
            assertTrue(e.getMessage(), e.problems().get(0).message().contains("JSON 语法错误"));
        }
    }

    @Test
    public void 一行不是对象时报错() throws IOException {
        Path file = write("prop.jsonl", "[1,2,3]\n");

        try {
            JsonlReader.read(file, PROPS);
            fail("应当报错");
        } catch (ConfigLoadException e) {
            assertTrue(e.getMessage(), e.problems().get(0).message().contains("不是 JSON 对象"));
        }
    }

    @Test
    public void 多个问题一次报全() throws IOException {
        Path file = write("prop.jsonl", """
                {"id":"x","name":"甲"}
                {"id":2}
                {"id":3,"name":"丙"}
                {"id":3,"name":"丁"}
                """);

        try {
            JsonlReader.read(file, PROPS);
            fail("应当报错");
        } catch (ConfigLoadException e) {
            // 第 1 行类型错、第 2 行缺名字、第 4 行主键重复
            assertEquals("四行里有三行不合格，应当一次报全：" + e.problems(), 3, e.problems().size());
        }
    }

    @Test
    public void 文件名与表名不一致时直接拒绝() throws IOException {
        Path file = write("currency.jsonl", "{\"id\":1,\"name\":\"甲\"}\n");

        try {
            JsonlReader.read(file, PROPS);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("不一致"));
        }
    }
}
