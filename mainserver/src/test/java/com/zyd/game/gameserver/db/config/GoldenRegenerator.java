package com.zyd.game.gameserver.db.config;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import org.junit.Assume;
import org.junit.Test;

import com.zyd.game.gameserver.db.group.DbSelector;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * <b>工具：从当前基线资源库重新生成 golden</b>（不是常规用例 —— 默认跳过）。
 *
 * <p>为什么要它：外部 {@code DbResource} 已删除，golden 的「外部答案」无法再生成；
 * 而本地基线（{@code 92-resource.local-overlay.sql}）在 2026-12-03 有意改过
 * （库组算法按生产契约分组：{@code user}/{@code account}/{@code userlog} 仍是分段+哈希，
 * 但 {@code hashDivisor=1} 让本地单库可用；{@code zone}/{@code zonelog}/{@code sdk} 按 id 单库；
 * {@code user_z18} 独立成 {@code userzone} 组），golden 必须跟着变。
 * 生成方式与 {@code archive/plans/done/dbconnector-exit-plan.md} §15 的口径一致：用自有加载器对基线跑一遍、固化。
 *
 * <p><b>怎么用</b>：{@code mvn -o test -Dtest=GoldenRegenerator -Dgolden.regenerate=true
 * -Dplatform.resource.db.properties=<资源库 properties>}。默认跳过 —— 让它平时也跑，
 * 等于「把任何漂移自动写成通过」，那 golden 就白留了。
 */
public class GoldenRegenerator {

    private static final String PROPERTY = "platform.resource.db.properties";

    @Test
    public void regenerate() throws Exception {
        Assume.assumeTrue("只在 -Dgolden.regenerate=true 时重写 golden（默认跳过，避免把漂移写成通过）",
                Boolean.getBoolean("golden.regenerate"));
        String path = System.getProperty(PROPERTY);
        Properties props;
        if (path == null || path.isBlank()) {
            props = com.zyd.game.gameserver.db.MainserverTestDatabase.resourceProperties();
        } else {
            props = new Properties();
            try (InputStream in = Files.newInputStream(Path.of(path))) {
                props.load(in);
            }
        }
        String url = props.getProperty("url");
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        List<DbGroupSpec> specs = ResourceDbConfigLoader.load(new Jdbc(new DriverManagerDataSource(
                url, props.getProperty("user"), props.getProperty("password"))),
                props.getProperty("appScopes", "mainserver").split("/"));

        writeResource(Path.of("src/test/resources/golden/resource-db.tsv"), specs);
        writeSelector(Path.of("src/test/resources/golden/db-selector.tsv"), specs);
    }

    private static void writeResource(Path file, List<DbGroupSpec> specs) throws Exception {
        List<String> lines = new ArrayList<>();
        lines.add("# kind\tgroup\talias\tfield\tvalue");
        List<DbGroupSpec> sorted = new ArrayList<>(specs);
        sorted.sort((a, b) -> a.groupName().compareTo(b.groupName()));
        for (DbGroupSpec group : sorted) {
            lines.add("GROUP\t" + group.groupName() + "\t-\tclassName\t" + group.className());
            lines.add("GROUP\t" + group.groupName() + "\t-\tproperties\t" + sortMap(group.otherProperties()));
            for (DbSpec db : group.dbs()) {
                lines.add("DB\t" + group.groupName() + "\t" + db.aliasName() + "\trealName\t" + db.realName());
                lines.add("DB\t" + group.groupName() + "\t" + db.aliasName() + "\tenableDbMonitor\t"
                        + db.enableDbMonitor());
                lines.add("DB\t" + group.groupName() + "\t" + db.aliasName() + "\tenableMasterSlave\t"
                        + db.enableMasterSlave());
                lines.add("DB\t" + group.groupName() + "\t" + db.aliasName() + "\tenableJdbcMonitor\t"
                        + db.enableJdbcMonitor());
                for (int i = 0; i < db.connPools().size(); i++) {
                    ConnPoolSpec pool = db.connPools().get(i);
                    String where = "POOL\t" + group.groupName() + "\t" + db.aliasName() + "#" + i;
                    lines.add(where + "\tclassName\t" + pool.className());
                    lines.add(where + "\tdriver\t" + pool.driver());
                    lines.add(where + "\turl\t" + pool.url());
                    lines.add(where + "\tuser\t" + pool.user());
                    lines.add(where + "\tproperties\t" + sortMap(pool.properties()));
                }
            }
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    private static void writeSelector(Path file, List<DbGroupSpec> specs) throws Exception {
        List<String> kept = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (!line.startsWith("BASE\t")) {
                kept.add(line);
            }
        }
        List<DbGroupSpec> sorted = new ArrayList<>(specs);
        sorted.sort((a, b) -> a.groupName().compareTo(b.groupName()));
        long[] ids = {0, -1, 1, 2, 3, 4, 10, 999999, 1000000, 1000001, 2000001, 4000000, 4000001};
        for (DbGroupSpec group : sorted) {
            String name = group.groupName();
            kept.add("BASE\t" + name + "\tCLASS\t-\t" + group.className());
            kept.add("BASE\t" + name + "\tDBS\t-\t" + sortedNames(DbSelector.selectAll(group)));
            kept.add("BASE\t" + name + "\tDEFAULT\t-\t" + nvl(DbSelector.selectDefault(group)));
            kept.add("BASE\t" + name + "\tREGEX:.*\t-\t" + sortedNames(DbSelector.selectMatching(group, ".*")));
            kept.add("BASE\t" + name + "\tREGEX:" + name + "_.*\t-\t"
                    + sortedNames(DbSelector.selectMatching(group, name + "_.*")));
            for (long id : ids) {
                String actual;
                try {
                    actual = nvl(DbSelector.select(group, id));
                } catch (RuntimeException e) {
                    actual = "EX:" + e.getClass().getSimpleName();
                }
                kept.add("BASE\t" + name + "\tID\t" + id + "\t" + actual);
            }
        }
        Files.write(file, kept, StandardCharsets.UTF_8);
    }

    private static String sortedNames(List<String> names) {
        List<String> copy = new ArrayList<>(names);
        Collections.sort(copy);
        return String.join(",", copy);
    }

    private static String nvl(String value) {
        return value == null ? "<null>" : value;
    }

    private static String sortMap(Map<String, String> map) {
        Map<String, String> sorted = new TreeMap<>(map);
        StringBuilder text = new StringBuilder();
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            if (text.length() > 0) {
                text.append(';');
            }
            text.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return text.toString();
    }
}
