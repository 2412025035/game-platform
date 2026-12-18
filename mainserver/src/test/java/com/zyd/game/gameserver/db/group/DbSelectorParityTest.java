package com.zyd.game.gameserver.db.group;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.junit.Assume;
import org.junit.Test;

import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.DbSpec;
import com.zyd.game.gameserver.db.config.ResourceDbConfigLoader;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * {@link DbSelector} 的 <b>golden 向量</b>用例：外部三种库组实现在固定输入下的答案已固化在
 * {@code /golden/db-selector.tsv}。
 *
 * <h2>为什么这条是全工程最要紧的守卫之一</h2>
 * 选库错一位，现象是「某个玩家查不到数据 / 存档写进了别的库」，而所有 SQL 都执行成功 ——
 * 没有异常、没有日志，只有「人不见了」。外部实现是这套数据的既有事实来源，所以先把它的答案固定。
 *
 * <h2>为什么是 golden 而不是实时对照</h2>
 * 外部 {@code dbconnector} 已于 2026-11-19 从 test 作用域删除（无 {@code <licenses>} 声明 =
 * 不可再分发）。答案由外部实现跑一遍后固化成文件；证明力不变，只是不再现场算。
 * <b>失效条件</b>：改了选库语义（例如分段/哈希公式）时必须重新生成 golden，
 * 否则这条会退化成「守住旧行为」。生成方式见 {@code docs/plans/done/dbconnector-exit-plan.md} §15。
 *
 * <h2>两类输入</h2>
 * <ul>
 *   <li><b>SYN</b>：手工构造的三种形状 —— 1 个库（{@code SingleDbGroup}）、4 个库按 id
 *       （{@code IdSingleDbGroup}）、4 个库分段+哈希（{@code IdSegmentHashDbGroup}，
 *       {@code segmentedStep=1000000} / {@code hashDivisor=2} / {@code availableIdRanges=0-4000000}）。
 *       <b>不依赖任何数据库</b>，所以默认构建就会跑；</li>
 *   <li><b>BASE</b>：基线资源库（{@code -Dplatform.resource.db.properties}），
 *       由 {@link ResourceDbConfigLoader} 读出配置树，再与 golden 里的基线答案逐项对照。
 *       缺属性时<b>跳过</b>（与其它真实库用例同一约定）。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code DbSelector.selectSegmentHash} 里的 {@code id % segmentedStep % hashDivisor}
 * 改成 {@code id % hashDivisor} → {@code synuser} 的 id=1000001 那条红；
 * 把 {@code index = id - 1} 改成 {@code id} → {@code synzone} 那组红。
 */
public class DbSelectorParityTest {

    private static final String PROPERTY = "platform.resource.db.properties";

    private static final String GOLDEN = "/golden/db-selector.tsv";

    private static final String SINGLE = "com.zyd.game.gameserver.db.runtime.SingleDbGroup";

    private static final String ID_SINGLE = "com.zyd.game.gameserver.db.runtime.IdSingleDbGroup";

    private static final String ID_SEGMENT_HASH = "com.zyd.game.gameserver.db.runtime.IdSegmentHashDbGroup";

    // ==================== SYN：不依赖数据库 ====================

    @Test
    public void syntheticShapesMatchGoldenVectors() throws Exception {
        Map<String, DbGroupSpec> specs = new LinkedHashMap<String, DbGroupSpec>();
        specs.put("synsingle", spec(SINGLE, "synsingle", Collections.<String, String>emptyMap(),
                "synsingle_0"));
        specs.put("synzone", spec(ID_SINGLE, "synzone", Collections.<String, String>emptyMap(),
                "synzone_0", "synzone_1", "synzone_2", "synzone_3"));
        Map<String, String> segment = new LinkedHashMap<String, String>();
        segment.put("segmentedStep", "1000000");
        segment.put("hashDivisor", "2");
        segment.put("availableIdRanges", "0-4000000");
        specs.put("synuser", spec(ID_SEGMENT_HASH, "synuser", segment,
                "synuser_0_0", "synuser_0_1", "synuser_1_0", "synuser_1_1"));

        int compared = 0;
        for (String line : readGolden()) {
            if (!line.startsWith("SYN\t")) {
                continue;
            }
            String[] f = line.split("\t", -1);
            DbGroupSpec group = specs.get(f[1]);
            assertNotNull("golden 里有未登记的合成库组：" + f[1], group);
            assertGoldenLine(group, f[2], f[3], f[4], line);
            compared++;
        }
        assertTrue("SYN 段应有足够多的 golden 行（文件被截断？）：" + compared, compared >= 20);
    }

    // ==================== BASE：基线资源库 ====================

    @Test
    public void baselineGroupsMatchGoldenVectors() throws Exception {
        String path = System.getProperty(PROPERTY);
        Assume.assumeTrue("未提供 -D" + PROPERTY + "，跳过基线选库对照", path != null && !path.isBlank());
        Assume.assumeTrue("properties 文件不存在：" + path, Files.isRegularFile(Path.of(path)));

        Map<String, DbGroupSpec> specs = loadBaselineSpecs(path);
        int groups = 0;
        int compared = 0;
        for (String line : readGolden()) {
            if (!line.startsWith("BASE\t")) {
                continue;
            }
            String[] f = line.split("\t", -1);
            DbGroupSpec group = specs.get(f[1]);
            assertNotNull("自有配置树里没有这个库组：" + f[1], group);
            assertGoldenLine(group, f[2], f[3], f[4], line);
            compared++;
        }
        for (String groupName : specs.keySet()) {
            if (hasBaseGroup(groupName)) {
                groups++;
            }
        }
        assertTrue("基线里应至少对照 5 个库组：" + groups, groups >= 5);
        assertTrue("BASE 段应有足够多的 golden 行：" + compared, compared >= 50);
    }

    private static boolean hasBaseGroup(String groupName) throws Exception {
        for (String line : readGolden()) {
            if (line.startsWith("BASE\t" + groupName + "\tCLASS\t")) {
                return true;
            }
        }
        return false;
    }

    // ==================== 断言与工具 ====================

    private static void assertGoldenLine(DbGroupSpec group, String kind, String idOrRegex,
                                         String expected, String line) {
        if ("CLASS".equals(kind)) {
            assertEquals("库组「" + group.groupName() + "」的实现类不同：" + line,
                    expected, group.className());
            return;
        }
        if ("DBS".equals(kind)) {
            assertEquals("库组「" + group.groupName() + "」的库集合不同：" + line,
                    expected, sortedNames(DbSelector.selectAll(group)));
            return;
        }
        if ("DEFAULT".equals(kind)) {
            assertEquals("库组「" + group.groupName() + "」的默认库不同：" + line,
                    expected, nvl(DbSelector.selectDefault(group)));
            return;
        }
        if (kind.startsWith("REGEX:")) {
            String regex = kind.substring("REGEX:".length());
            assertEquals("库组「" + group.groupName() + "」按正则 " + regex + " 过滤的结果不同：" + line,
                    expected, sortedNames(DbSelector.selectMatching(group, regex)));
            return;
        }
        if ("ID".equals(kind)) {
            long id = Long.parseLong(idOrRegex);
            String actual;
            try {
                actual = nvl(DbSelector.select(group, id));
            } catch (RuntimeException e) {
                actual = "EX:" + e.getClass().getSimpleName();
            }
            assertEquals("库组「" + group.groupName() + "」在 id=" + id + " 时选到的库不同：" + line,
                    expected, actual);
            return;
        }
        throw new IllegalStateException("golden 里有不认识的 kind：" + kind);
    }

    private static String sortedNames(List<String> names) {
        List<String> copy = new ArrayList<String>(names);
        Collections.sort(copy);
        return String.join(",", copy);
    }

    private static String nvl(String value) {
        return value == null ? "<null>" : value;
    }

    private static DbGroupSpec spec(String className, String groupName, Map<String, String> otherProperties,
                                    String... aliases) {
        List<DbSpec> dbs = new ArrayList<DbSpec>();
        for (String alias : aliases) {
            dbs.add(new DbSpec(alias, alias, groupName, false, false, false,
                    Collections.<com.zyd.game.gameserver.db.config.ConnPoolSpec>emptyList()));
        }
        return new DbGroupSpec(className, groupName, otherProperties, dbs);
    }

    private static Map<String, DbGroupSpec> loadBaselineSpecs(String path) throws Exception {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            props.load(in);
        }
        String url = props.getProperty("url");
        if (url != null && url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        String appScopes = props.getProperty("appScopes", "mainserver");
        Map<String, DbGroupSpec> specs = new LinkedHashMap<String, DbGroupSpec>();
        for (DbGroupSpec group : ResourceDbConfigLoader.load(
                new Jdbc(new DriverManagerDataSource(url, props.getProperty("user"),
                        props.getProperty("password"))), appScopes.split("/"))) {
            specs.put(group.groupName(), group);
        }
        return specs;
    }

    private static List<String> readGolden() throws Exception {
        List<String> lines = new ArrayList<String>();
        try (InputStream in = DbSelectorParityTest.class.getResourceAsStream(GOLDEN)) {
            if (in == null) {
                throw new IllegalStateException("找不到 golden 资源：" + GOLDEN
                        + "（应在 src/test/resources 下）");
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        }
        return lines;
    }
}
