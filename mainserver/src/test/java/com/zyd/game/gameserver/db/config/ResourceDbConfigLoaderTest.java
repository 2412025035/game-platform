package com.zyd.game.gameserver.db.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * {@link ResourceDbConfigLoader} 的<b>真实资源库</b>用例：自己读出来的树必须与
 * <b>golden 向量</b>逐项相等（{@code /golden/resource-db.tsv}）。
 *
 * <h2>为什么必须有一条「整棵树」的守卫</h2>
 * 配置树抄错的表现不是「起不来」，而是「连到了别的库」「池参数不对」「库名没补上」——
 * 这些都要到某个业务 SQL 失败时才暴露。golden 把「同一份资源库 → 同一棵树」变成可执行断言。
 *
 * <h2>为什么是 golden 而不是实时对照</h2>
 * 外部 {@code dbconnector} 已于 2026-11-19 从 test 作用域删除（无 {@code <licenses>} 声明 =
 * 不可再分发）。答案由外部 {@code DbResource} 对基线资源库跑一遍后固化；证明力不变。
 * <b>失效条件</b>：基线资源库（{@code game-platform/db/schema/90-*.sql} + {@code 92-local-*.sql}）改了
 * 库组 / 库 / 池参数时，必须重新生成 golden，否则这条会守住旧配置。生成方式见
 * {@code docs/plans/done/dbconnector-exit-plan.md} §15。
 *
 * <h2>为什么用独立属性文件</h2>
 * 别的真实库用例用 {@code -Dplatform.db.properties} 指向业务库；本用例必须指向<b>资源库</b>
 * （{@code resourceconf} / {@code LogicDbSource} / {@code PhysicalDbSource} 在那里面），
 * 所以用 {@code -Dplatform.resource.db.properties}，避免两边互相踩。
 *
 * <h2>golden 里<b>不含口令</b></h2>
 * 口令（明文或摘要）不进仓库：golden 只断言「每个池都有非空口令」，
 * 解密算法本身由 {@code PwdCryptTest} 的四组向量固定。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code db} 作用域的形状从 {@code [库组, 库别名]} 改成 {@code [库别名, 库组]} →
 * 池的 URL / 账号对不上（golden 红）；把 {@code ${IP}} 替换删掉 → {@code urlContainsIpSubstitution} 红。
 */
public class ResourceDbConfigLoaderTest {

    private static final String PROPERTY = "platform.resource.db.properties";

    private static final String GOLDEN = "/golden/resource-db.tsv";

    private static List<DbGroupSpec> ours;

    @BeforeClass
    public static void setUp() {
        String path = System.getProperty(PROPERTY);
        Assume.assumeTrue("未提供 -D" + PROPERTY + "，跳过真实资源库用例", path != null && !path.isBlank());
        Assume.assumeTrue("properties 文件不存在：" + path, Files.isRegularFile(Path.of(path)));
        Properties props = load(path);
        String url = props.getProperty("url");
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        String appScopes = props.getProperty("appScopes", "mainserver");
        ours = ResourceDbConfigLoader.load(new Jdbc(new DriverManagerDataSource(url,
                props.getProperty("user"), props.getProperty("password"))), appScopes.split("/"));
    }

    @AfterClass
    public static void tearDown() {
        ours = null;
    }

    private static Properties load(String path) {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            props.load(in);
        } catch (Exception e) {
            throw new IllegalStateException("读取 " + path + " 失败", e);
        }
        return props;
    }

    /**
     * 整棵树与 golden 逐项对照：库组集合 / 组实现类 / 组属性 / 每个库的四个字段 / 每个池的五个字段。
     */
    @Test
    public void treeMatchesGoldenVectors() throws Exception {
        Map<String, Map<String, String>> groupFields = new LinkedHashMap<String, Map<String, String>>();
        Map<String, Map<String, String>> dbFields = new LinkedHashMap<String, Map<String, String>>();
        Map<String, Map<String, String>> poolFields = new LinkedHashMap<String, Map<String, String>>();
        for (String line : readGolden()) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split("\t", -1);
            if ("GROUP".equals(f[0])) {
                put(groupFields, f[1], f[3], f[4]);
            } else if ("DB".equals(f[0])) {
                put(dbFields, f[1] + "|" + f[2], f[3], f[4]);
            } else if ("POOL".equals(f[0])) {
                put(poolFields, f[1] + "|" + f[2], f[3], f[4]);
            }
        }

        Map<String, DbGroupSpec> oursByName = new LinkedHashMap<String, DbGroupSpec>();
        for (DbGroupSpec group : ours) {
            oursByName.put(group.groupName(), group);
        }
        Set<String> expectedGroups = new LinkedHashSet<String>(groupFields.keySet());
        assertEquals("库组集合必须与 golden 一致", expectedGroups, oursByName.keySet());
        assertTrue("golden 里应至少 5 个库组：" + expectedGroups, expectedGroups.size() >= 5);

        for (Map.Entry<String, DbGroupSpec> entry : oursByName.entrySet()) {
            String groupName = entry.getKey();
            DbGroupSpec group = entry.getValue();
            Map<String, String> gf = groupFields.get(groupName);
            assertEquals("库组「" + groupName + "」的实现类", gf.get("className"), group.className());
            assertEquals("库组「" + groupName + "」的组级属性", gf.get("properties"),
                    sortMap(group.otherProperties()));

            Map<String, DbSpec> oursDbs = new LinkedHashMap<String, DbSpec>();
            for (DbSpec db : group.dbs()) {
                oursDbs.put(db.aliasName(), db);
            }
            assertEquals("库组「" + groupName + "」的库集合必须与 golden 一致",
                    expectedDbAliases(dbFields, groupName), oursDbs.keySet());

            for (Map.Entry<String, DbSpec> dbEntry : oursDbs.entrySet()) {
                String alias = dbEntry.getKey();
                DbSpec db = dbEntry.getValue();
                Map<String, String> df = dbFields.get(groupName + "|" + alias);
                assertNotNull("golden 里没有库：" + groupName + "|" + alias, df);
                assertEquals("库「" + alias + "」的 realName", df.get("realName"), db.realName());
                assertEquals("库「" + alias + "」的 enableDbMonitor",
                        df.get("enableDbMonitor"), String.valueOf(db.enableDbMonitor()));
                assertEquals("库「" + alias + "」的 enableMasterSlave",
                        df.get("enableMasterSlave"), String.valueOf(db.enableMasterSlave()));
                assertEquals("库「" + alias + "」的 enableJdbcMonitor",
                        df.get("enableJdbcMonitor"), String.valueOf(db.enableJdbcMonitor()));

                for (int i = 0; i < db.connPools().size(); i++) {
                    ConnPoolSpec pool = db.connPools().get(i);
                    String where = groupName + "|" + alias + "#" + i;
                    Map<String, String> pf = poolFields.get(where);
                    assertNotNull("golden 里没有池：" + where, pf);
                    assertEquals("池 " + where + " 的实现类", pf.get("className"), pool.className());
                    assertEquals("池 " + where + " 的驱动", pf.get("driver"), pool.driver());
                    assertEquals("池 " + where + " 的 URL", pf.get("url"), pool.url());
                    assertEquals("池 " + where + " 的账号", pf.get("user"), pool.user());
                    assertEquals("池 " + where + " 的属性", pf.get("properties"), sortMap(pool.properties()));
                    assertTrue("池 " + where + " 的口令必须已解密且非空（golden 不存口令，只查非空）",
                            pool.password() != null && !pool.password().isEmpty());
                }
            }
        }
    }

    private static Set<String> expectedDbAliases(Map<String, Map<String, String>> dbFields, String groupName) {
        Set<String> aliases = new LinkedHashSet<String>();
        String prefix = groupName + "|";
        for (String key : dbFields.keySet()) {
            if (key.startsWith(prefix)) {
                aliases.add(key.substring(prefix.length()));
            }
        }
        return aliases;
    }

    private static void put(Map<String, Map<String, String>> target, String key, String field, String value) {
        Map<String, String> fields = target.get(key);
        if (fields == null) {
            fields = new LinkedHashMap<String, String>();
            target.put(key, fields);
        }
        fields.put(field, value);
    }

    @Test
    public void urlContainsIpSubstitution() {
        List<String> urls = new ArrayList<String>();
        for (DbGroupSpec group : ours) {
            for (DbSpec db : group.dbs()) {
                for (ConnPoolSpec pool : db.connPools()) {
                    urls.add(pool.url());
                }
            }
        }
        assertFalse("至少应读到一个连接池（否则这个用例什么也没验证）", urls.isEmpty());
        for (String url : urls) {
            assertFalse("${IP} 必须被替换：" + url, url.contains("${IP}"));
            assertFalse("${Port} 必须被替换：" + url, url.contains("${Port}"));
        }
    }

    @Test
    public void groupClassNamesComeFromTheResourceDatabase() {
        // 基线配置里：user/account/userlog 是 IdSegmentHashDbGroup，zone/zonelog/sdk 是 IdSingleDbGroup
        Map<String, String> byName = new LinkedHashMap<String, String>();
        for (DbGroupSpec group : ours) {
            byName.put(group.groupName(), group.className());
        }
        if (byName.containsKey("user")) {
            assertTrue("user 组应是分段+哈希：" + byName.get("user"),
                    byName.get("user").endsWith("IdSegmentHashDbGroup"));
        }
        if (byName.containsKey("zone")) {
            assertTrue("zone 组应是按 id 选库：" + byName.get("zone"),
                    byName.get("zone").endsWith("IdSingleDbGroup"));
        }
    }

    @Test
    public void noPasswordLeaksIntoToString() {
        for (DbGroupSpec group : ours) {
            for (DbSpec db : group.dbs()) {
                for (ConnPoolSpec pool : db.connPools()) {
                    assertFalse("ConnPoolSpec.toString() 不能带口令：" + pool,
                            pool.password() != null && !pool.password().isEmpty()
                                    && pool.toString().contains(pool.password()));
                }
            }
        }
    }

    private static String sortMap(Map<String, String> map) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : new TreeMap<String, String>(map).entrySet()) {
            if (sb.length() > 0) {
                sb.append(';');
            }
            sb.append(entry.getKey()).append('=')
                    .append(entry.getValue() == null ? "<null>" : entry.getValue());
        }
        return sb.toString();
    }

    private static List<String> readGolden() throws Exception {
        List<String> lines = new ArrayList<String>();
        try (InputStream in = ResourceDbConfigLoaderTest.class.getResourceAsStream(GOLDEN)) {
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
