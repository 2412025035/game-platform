package com.zyd.game.protobuf.support;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@link ProtoResourceConsistency} 的验收：<b>一致时报 0、协议删了消息后能报出悬空条目</b>。
 *
 * <h2>为什么这条用例值得存在</h2>
 * 两个池的重载语义相反（描述符整体替换、映射累积），而<b>两个池都报"加载成功"</b>。
 * 于是"协议删了消息、映射还指着它"这个部署错误在重载时完全静默 ——
 * 症状要等第一条该 cmd 的请求进来才出现（cmd 查得到类名、建消息报 type not exist），
 * 而那时排查方向通常是"协议版本不对"，不会想到"映射表是累加的"。
 * 本用例把这条不一致变成一次可断言的计数。
 *
 * <h2>两个池是进程级单例，用例内的顺序是刻意的</h2>
 * 测试样例先装好、断言一致（{@code dangling=0}），再追加一份"指向不存在消息"的映射，
 * 断言悬空数涨到 1。<b>两条断言写在同一个方法里</b>：映射池没有"清空"API
 * （累加是它的既定语义），拆成两个方法就会变成"谁先跑谁决定结果"。
 * 追加的那条 cmd 只多出一条映射，不影响本模块其它用例（它们只查自己那条 cmd）。
 */
public class ProtoResourceConsistencyTest {

    @ClassRule
    public static final TemporaryFolder TMP = new TemporaryFolder();

    private static Path fixtureDir;

    @BeforeClass
    public static void loadFixture() throws Exception {
        fixtureDir = ProtoFixture.write(TMP.newFolder("proto").toPath());
        ProtoFixture.loadIntoPools(fixtureDir);
    }

    @Test
    public void consistentResourcesReportZeroAndMissingMessageIsReported() throws Exception {
        ProtoResourceConsistency.Report clean = ProtoResourceConsistency.check();
        assertEquals("夹具装好后不该有悬空条目：" + clean.summary(), 0, clean.danglingCount());
        assertTrue("映射条目数至少要包含夹具那两条（上下行各一条）", clean.mappingCount() >= 2);
        assertTrue("一致时不该有样例", clean.samples().isEmpty());

        // 模拟"协议里删掉了一个消息、映射表还留着它"：描述符池里没有 test.proto.Gone
        Path staleDir = TMP.newFolder("stale").toPath();
        String staleCmd = "C_GONE";
        Files.write(staleDir.resolve("stale_mapping.xml"),
                ProtoFixture.mappingXml(staleCmd, "Gone", "Gone").getBytes(StandardCharsets.UTF_8));
        ProtobufMappingPool.instance.loadFiles(staleDir.resolve("stale_mapping.xml").toString());

        ProtoResourceConsistency.Report stale = ProtoResourceConsistency.check();
        assertNotNull(stale);
        // 一份映射文件里 req / resp 各一条，两条都指向不存在的消息 —— 所以是 2 而不是 1。
        assertEquals("必须报出那两条悬空映射（上下行各一条）：" + stale.summary(), 2, stale.danglingCount());
        assertEquals(2, stale.samples().size());
        String sample = stale.samples().get(0);
        assertTrue("样例要带方向：" + sample, sample.startsWith("REQUEST ") || sample.startsWith("RESPONSE "));
        assertTrue("样例要带 cmd 与消息名：" + sample,
                sample.contains(staleCmd) && sample.contains(ProtoFixture.PACKAGE + ".Gone"));
    }
}
