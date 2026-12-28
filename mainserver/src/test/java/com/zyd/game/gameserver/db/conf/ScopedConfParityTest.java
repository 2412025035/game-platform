package com.zyd.game.gameserver.db.conf;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.Test;

import com.zyd.game.gameserver.db.conf.ScopedConf.ConfRow;

/**
 * {@link ScopedConf} 的规则用例：<b>通配 / 优先级 / 应用范围过滤</b>，以及与外部实现的对照。
 *
 * <h2>为什么这条必须存在</h2>
 * 资源库配置的优先级规则抄错任何一条，现象都是「读到了别人的配置」，而配置本身看起来完全正常 ——
 * 例如 {@code MaxTotal} 取了通配行的 100 而不是用户库那行的 300，表现为「连接池莫名其妙不够用」。
 *
 * <h2>为什么「应用范围」那一组不与外部实现对照</h2>
 * 外部实现把「行 {@code ConfScopes} + 行 {@code AppScopes}」拼成一个元组再逐位比较，
 * 而查找只会从右往左放宽 —— 于是「{@code ConfScopes} 全通配 + {@code AppScopes} 具体」这种行
 * <b>永远命中不了</b>，{@code AppScopes} 这一列等于无效。基线里正好有这样一行
 * （{@code db/%/%/mainserver/enableJdbcMonitor=true}），而本项目的 {@code Resource_AppScopes}
 * 就是 {@code mainserver} —— 也就是这行一直是死的。本实现<b>有意修复</b>（前缀匹配 + 具体优先），
 * 所以那一组只能断言「修好之后是什么」，不能拿去和外部实现比。
 *
 * <h2>外部实现删掉之后（2026-11-19）</h2>
 * 与外部实现的<b>实时对照</b>已换成 <b>golden 向量</b>（{@code /golden/scoped-conf.tsv}）：
 * 用外部实现跑一遍把答案固化，然后从 {@code mainserver/pom.xml} 删掉 {@code dbconnector}。
 * 纯自有断言（通配 / 优先级 / 应用范围）不受影响，长期有效。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code ScopedConfMap#getConfValue} 的 {@code self2max()} 换成 {@code max2self()} →
 * 通配/优先级两组红；把 {@code AppScopeLayer#appliesTo} 改成恒 {@code true} →
 * {@link #appScopedRowsOnlyApplyWhenPrefixMatches()} 红；把 {@code getConfStringValue} 的
 * 「没配就返回默认值」删掉 → golden 那组的 {@code VAL ... DEF} 行红。
 */
public class ScopedConfParityTest {

    /** 一行配置：AppScopes / ConfType / ConfScopes / ConfKey / ConfValue。 */
    private static ConfRow row(String appScopes, String type, String scopes, String key, String value) {
        return new ConfRow(appScopes, type, scopes, key, value);
    }

    /** 全部 {@code AppScopes=%}：这一组可以拿去和外部实现逐项对照。 */
    private static List<ConfRow> wildcardRows() {
        List<ConfRow> rows = new ArrayList<ConfRow>();
        rows.add(row("%", "connPool", "%/%", "MaxTotal", "100"));
        rows.add(row("%", "connPool", "user/%", "MaxTotal", "200"));
        rows.add(row("%", "connPool", "user/userdb1", "MaxTotal", "300"));
        rows.add(row("%", "connPool", "user/%", "MaxIdle", "20"));
        rows.add(row("%", "redisSource", "%", "Source", "session,counter"));
        return rows;
    }

    /** 含「按应用范围配置」的行，形状与基线一致（ConfScopes 全通配 + AppScopes 具体）。 */
    private static List<ConfRow> appScopedRows() {
        List<ConfRow> rows = new ArrayList<ConfRow>();
        rows.add(row("%", "connPool", "%/%", "MaxTotal", "100"));
        rows.add(row("mainserver", "connPool", "%/%", "MaxTotal", "500"));
        rows.add(row("%", "db", "%/%", "enableJdbcMonitor", "false"));
        rows.add(row("mainserver", "db", "%/%", "enableJdbcMonitor", "true"));
        return rows;
    }

    // ============ 第 1 组：纯自有断言 ============

    @Test
    public void wildcardRulesAreAsDocumented() {
        ScopedConf conf = ScopedConf.fromRows(new String[]{"test"}, wildcardRows());

        assertEquals("最具体的行优先", "300",
                conf.getConfStringValue("connPool", "MaxTotal", null, new String[]{"user", "userdb1"}));
        assertEquals("上一级通配行兜底", "200",
                conf.getConfStringValue("connPool", "MaxTotal", null, new String[]{"user", "userdb2"}));
        assertEquals("与 user 无关的范围落到最宽的通配行", "100",
                conf.getConfStringValue("connPool", "MaxTotal", null, new String[]{"zone", "z1"}));
        assertEquals("没配的键返回默认值", "7",
                conf.getConfStringValue("connPool", "MaxWaitMillis", "7", new String[]{"user", "userdb1"}));
        assertNull("没配的键且无默认值返回 null",
                conf.getConfStringValue("connPool", "MaxWaitMillis", null, new String[]{"user", "userdb1"}));

        Map<String, String> merged = conf.getConfMap("connPool", new String[]{"user", "userdb1"});
        assertEquals("整表合并时更具体的覆盖更宽的", "300", merged.get("MaxTotal"));
        assertEquals("只在上层出现的键也要带下来", "20", merged.get("MaxIdle"));

        assertEquals("布尔值按字符串解析", Boolean.FALSE,
                conf.getConfBooleanValue("connPool", "Missing", Boolean.FALSE, null));
        assertEquals("整数按字符串解析", Integer.valueOf(100),
                conf.getConfIntegerValue("connPool", "MaxTotal", null, new String[]{"other"}));
        assertTrue("不存在的 ConfType 返回空表", conf.getConfMap("noSuchType", null).isEmpty());
    }

    @Test
    public void appScopedRowsOnlyApplyWhenPrefixMatches() {
        ScopedConf mainserver = ScopedConf.fromRows(new String[]{"mainserver"}, appScopedRows());
        assertEquals("AppScopes=mainserver 的行对 mainserver 生效（修复前是死的）", "true",
                mainserver.getConfStringValue("db", "enableJdbcMonitor", "false", new String[]{"user", "userdb1"}));

        ScopedConf prefix = ScopedConf.fromRows(new String[]{"mainserver", "pjc5"}, appScopedRows());
        assertEquals("前缀匹配：更长的应用范围也算命中", "true",
                prefix.getConfStringValue("db", "enableJdbcMonitor", "false", new String[]{"user", "userdb1"}));

        ScopedConf test = ScopedConf.fromRows(new String[]{"test"}, appScopedRows());
        assertEquals("别的应用范围不命中，落到通配行", "false",
                test.getConfStringValue("db", "enableJdbcMonitor", "false", new String[]{"user", "userdb1"}));
    }

    @Test
    public void appScopedRowsOverrideWildcardRows() {
        ScopedConf mainserver = ScopedConf.fromRows(new String[]{"mainserver"}, appScopedRows());
        assertEquals("同键时具体的应用范围覆盖通配", "500",
                mainserver.getConfStringValue("connPool", "MaxTotal", null, new String[]{"user", "userdb1"}));
        assertEquals("整表合并同样具体优先", "500",
                mainserver.getConfMap("connPool", new String[]{"user", "userdb1"}).get("MaxTotal"));

        ScopedConf test = ScopedConf.fromRows(new String[]{"test"}, appScopedRows());
        assertEquals("不命中时仍是通配行", "100",
                test.getConfStringValue("connPool", "MaxTotal", null, new String[]{"user", "userdb1"}));
    }

    @Test
    public void trailingWildcardsAreTrimmed() {
        // "%/%" 与 "%" 必须落到同一个键：再写一行 "%" 也不该出现「第二个通配键」
        List<ConfRow> rows = new ArrayList<ConfRow>();
        rows.add(row("%", "t", "%", "k", "v"));
        ScopedConf conf = ScopedConf.fromRows(new String[0], rows);
        assertEquals("尾部通配被裁掉后仍能命中", "v",
                conf.getConfStringValue("t", "k", null, new String[]{"a", "b"}));
    }

    // ============ 第 2 组：golden 向量（外部实现已退出，答案固化在资源文件里） ============

    /** 「ConfScopes 有多级」的一组行：确认通配裁剪与逐级放宽。 */
    private static List<ConfRow> multiLevelRows() {
        List<ConfRow> rows = new ArrayList<ConfRow>();
        rows.add(row("%", "connPool", "%/%/%", "MaxTotal", "100"));
        rows.add(row("%", "connPool", "user/%/%", "MaxTotal", "200"));
        rows.add(row("%", "connPool", "user/userdb1/%", "MaxTotal", "300"));
        return rows;
    }

    /**
     * 与 golden 向量逐行对照。
     *
     * <p><b>为什么是文件而不是「再调一次外部实现」</b>：外部 {@code dbconnector} 已于 2026-11-19
     * 从 test 作用域删除（无 {@code <licenses>} 声明 = 不可再分发）。但「配置优先级」这件事没有
     * 别的权威来源，所以用外部实现跑一遍、把答案固化成 {@code /golden/scoped-conf.tsv}，
     * 再让本用例逐行比对 —— 证明力与「实时对照」相同，只是答案不再现场算。
     *
     * <p><b>失效条件</b>：改了配置解析的语义（例如新增一个优先级维度）时，必须重新生成 golden，
     * 否则这条会退化成「守住旧行为」。生成方式见 {@code archive/plans/done/dbconnector-exit-plan.md} §15。
     */
    @Test
    public void matchesGoldenVectorsFromTheExternalImplementation() throws Exception {
        int maps = 0;
        int values = 0;
        for (String line : readGolden("/golden/scoped-conf.tsv")) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split("\t", -1);
            List<ConfRow> rows = "A".equals(f[0]) ? wildcardRows() : multiLevelRows();
            ScopedConf conf = ScopedConf.fromRows(f[1].split("/"), rows);
            String[] scopes = decodeScopes(f[3]);
            if ("MAP".equals(f[4])) {
                assertEquals("golden 整表不一致：" + line, f[7], sortMap(conf.getConfMap(f[2], scopes)));
                maps++;
            } else {
                String def = "<null>".equals(f[6]) ? null : f[6];
                String actual = conf.getConfStringValue(f[2], f[5], def, scopes);
                assertEquals("golden 单值不一致：" + line, f[7], actual == null ? "<null>" : actual);
                values++;
            }
        }
        assertTrue("golden 行数不对（文件被截断？）：maps=" + maps + " values=" + values,
                maps >= 100 && values >= 800);
    }

    private static String[] decodeScopes(String encoded) {
        if ("-".equals(encoded)) {
            return null;
        }
        if ("<null>".equals(encoded)) {
            return new String[]{null};
        }
        return encoded.split("/");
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

    private static List<String> readGolden(String resource) throws Exception {
        List<String> lines = new ArrayList<String>();
        try (InputStream in = ScopedConfParityTest.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("找不到 golden 资源：" + resource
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
