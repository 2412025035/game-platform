package com.zyd.game.gm.configparam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.zyd.game.config.params.ParamEntry;
import com.zyd.game.gm.peer.GmPeerCalls;
import com.zyd.game.misc.configparam.publish.ConfigParamBaseWriter;

/**
 * <b>「读一份参数快照，热更到服务器」</b>的行为契约。
 *
 * <p>这几条各自对应一次会静默出错的事故：
 * <ul>
 * <li><b>试运行不能写库</b>：默认 dryRun 就是为它存在的，写错了会永久改掉线上参数；</li>
 * <li><b>只写变化行</b>：整批重写会让 {@code UpdatedAtMs} 全部刷新，「这批改了什么」从此看不出来；</li>
 * <li><b>没变化就不通知</b>：否则每台服白刷一遍参数，日志里看起来像一次真实发布；</li>
 * <li><b>被覆盖遮蔽要报告</b>：不报告的话「推了没生效」必然发生一次；</li>
 * <li><b>通知失败不算发布失败</b>：base 已经在库里了，折成失败会让操作员以为什么都没发生；</li>
 * <li><b>路径必须落在白名单</b>：否则管理端等于一个任意文件读取器。</li>
 * </ul>
 */
public class GmParamPublishServiceTest {

    private static final long NOW = 1_700_000_000_000L;

    @Test
    public void dryRunComputesDiffWithoutWritingOrNotifying() throws IOException {
        FakeWriter writer = new FakeWriter().base("activity", "openCost", "200");
        List<String> called = new ArrayList<String>();
        GmParamPublishService service = service(writer, new FakeParams(NOW), called, List.of("10.0.0.1:9000"));

        GmParamPublishView view = service.publish("ops", "params.jsonl", jsonl(
                row("activity", "openCost", "180"),
                row("activity", "open", "1"),
                row("item", "flushIntervalMs", "1200")), "预热", true, true);

        assertFalse(view.applied(), "试运行绝不能写库");
        assertEquals(1, view.updated(), "openCost 从 200 变 180");
        assertEquals(2, view.inserted(), "open 与 item.flushIntervalMs 在 base 里都没有");
        assertEquals(0, view.unchanged());
        assertNull(view.batchVersion(), "试运行没有批次号");
        assertEquals(0, writer.publishCalls, "试运行不能调写入侧");
        assertTrue(called.isEmpty(), "试运行不能通知任何对端");
    }

    @Test
    public void publishWritesOnlyChangedRowsAndNotifies() throws IOException {
        FakeWriter writer = new FakeWriter()
                .base("activity", "openCost", "200")
                .base("activity", "open", "1");
        List<Map<String, String>> contexts = new ArrayList<Map<String, String>>();
        GmParamPublishService service = serviceWithCaller(writer, new FakeParams(NOW),
                (peer, context) -> {
                    contexts.add(context);
                    return "params keys=42";
                }, List.of("10.0.0.1:9000", "10.0.0.2:9000"), "tk");

        GmParamPublishView view = service.publish("ops", "params.jsonl", jsonl(
                row("activity", "openCost", "180"),
                row("activity", "open", "1")), "预热", false, true);

        assertTrue(view.applied());
        assertEquals(1, view.updated(), "只有 openCost 变了");
        assertEquals(1, view.unchanged(), "open 没变，不能被写进去");
        assertEquals(1, writer.publishedRows.size(), "未变化的行不能交给写入侧");
        assertEquals("activity.openCost", writer.publishedRows.get(0).id());
        assertEquals("180", writer.publishedRows.get(0).value());
        assertEquals("ops", writer.operator);
        assertEquals("预热", writer.reason);
        assertEquals(2, writer.rowsParsed, "解析行数要如实记下（2 行里只写了 1 行）");
        assertEquals(writer.batch, view.batchVersion().longValue());

        assertEquals(2, contexts.size());
        for (Map<String, String> context : contexts) {
            assertEquals("true", context.get("params"), "只刷运营参数，不能顺手刷真配置");
            assertEquals("tk", context.get("token"));
            assertTrue(context.get("requestId").startsWith("params:" + writer.batch),
                    "requestId 要能看出是哪一批：" + context);
        }
    }

    @Test
    public void unchangedFileWritesNothingAndNotifiesNobody() throws IOException {
        FakeWriter writer = new FakeWriter().base("activity", "openCost", "200");
        List<String> called = new ArrayList<String>();
        GmParamPublishService service = service(writer, new FakeParams(NOW), called, List.of("10.0.0.1:9000"));

        GmParamPublishView view = service.publish("ops", "params.jsonl",
                jsonl(row("activity", "openCost", "200")), "", false, true);

        assertTrue(view.applied());
        assertEquals(1, view.unchanged());
        assertNull(view.batchVersion(), "没有变化就没有批次号");
        assertEquals(0, writer.publishCalls, "没有变化不能写库（那会占掉一个批次号并刷新时间戳）");
        assertTrue(called.isEmpty(), "没有变化不能通知对端");
    }

    @Test
    public void reportsKeysMaskedByAnActiveOverride() throws IOException {
        FakeWriter writer = new FakeWriter().base("activity", "openCost", "200");
        FakeParams store = new FakeParams(NOW)
                .override("activity", "openCost", "150", "alice");
        GmParamPublishService service = service(writer, store, new ArrayList<String>(), List.of());

        GmParamPublishView view = service.publish("ops", "params.jsonl",
                jsonl(row("activity", "openCost", "180")), "", true, false);

        assertEquals(1, view.masked().size(), "被覆盖遮蔽的键必须出现在报告里");
        assertTrue(view.masked().get(0).contains("activity.openCost"), view.masked().get(0));
        assertTrue(view.masked().get(0).contains("alice"), "报告要说是谁覆盖的：" + view.masked().get(0));
    }

    @Test
    public void peerFailureDoesNotFailThePublish() throws IOException {
        FakeWriter writer = new FakeWriter().base("activity", "openCost", "200");
        GmParamPublishService service = serviceWithCaller(writer, new FakeParams(NOW),
                (peer, context) -> {
                    if (peer.startsWith("10.0.0.2")) {
                        throw new IllegalStateException("连接超时");
                    }
                    return "params keys=42";
                }, List.of("10.0.0.1:9000", "10.0.0.2:9000"), "");

        GmParamPublishView view = service.publish("ops", "params.jsonl",
                jsonl(row("activity", "openCost", "180")), "", false, true);

        assertTrue(view.applied(), "通知失败不能让「已经写进库」这件事被报成失败");
        assertEquals(1, view.okCount());
        assertEquals(1, view.failedCount());
        assertTrue(view.peers().get(1).detail().contains("超时"), view.peers().get(1).detail());
    }

    @Test
    public void notifyFalseSkipsPeers() throws IOException {
        FakeWriter writer = new FakeWriter();
        List<String> called = new ArrayList<String>();
        GmParamPublishService service = service(writer, new FakeParams(NOW), called, List.of("10.0.0.1:9000"));

        GmParamPublishView view = service.publish("ops", "params.jsonl",
                jsonl(row("activity", "openCost", "180")), "", false, false);

        assertTrue(view.applied());
        assertTrue(view.peers().isEmpty());
        assertTrue(called.isEmpty());
    }

    @Test
    public void forceNotifiesEvenWhenNothingChanged() throws IOException {
        FakeWriter writer = new FakeWriter().base("activity", "openCost", "200");
        List<Map<String, String>> contexts = new ArrayList<Map<String, String>>();
        GmParamPublishService service = serviceWithCaller(writer, new FakeParams(NOW),
                (peer, context) -> {
                    contexts.add(context);
                    return "params keys=1";
                }, List.of("10.0.0.1:9000"), "");

        GmParamPublishView view = service.publish("ops", "params.jsonl",
                jsonl(row("activity", "openCost", "200")), "", false, true, true);

        assertEquals(0, writer.publishCalls, "补通知不写库");
        assertEquals(1, view.unchanged());
        assertEquals(1, view.okCount(), "force=true 时即使没有变化也要通知（补通知场景）");
        assertTrue(contexts.get(0).get("requestId").startsWith("params:force:"),
                "补通知要换一个 requestId，否则对端会把它当成上一次的重复投递：" + contexts.get(0));
    }

    @Test
    public void pruneDeletesKeysMissingFromTheFile() throws IOException {
        // 整表替换：文件是「这个环境现在应该有哪些键」的完整答案。
        // 库里多出来的键（下线活动/废弃开关）必须删掉，否则它会一直生效。
        FakeWriter writer = new FakeWriter()
                .base("activity", "openCost", "200")
                .base("activity", "oldEvent", "1");
        GmParamPublishService service = service(writer, new FakeParams(NOW),
                new ArrayList<String>(), List.of());

        GmParamPublishView view = service.publish("ops", "params.jsonl",
                jsonl(row("activity", "openCost", "180")), "", false, false, true, true);

        assertEquals(1, view.deleted(), "文件里没有 activity.oldEvent，要删掉");
        assertEquals(List.of("activity.oldEvent"), view.deletedKeys());
        assertTrue(view.prune());
        assertEquals(1, writer.deletedKeys.size(), "删除要交给写入侧（与写入同一事务）");
        assertEquals("activity.oldEvent", writer.deletedKeys.get(0).table() + "."
                + writer.deletedKeys.get(0).key());
    }

    @Test
    public void dryRunListsWhatWouldBeDeletedWithoutDeleting() throws IOException {
        FakeWriter writer = new FakeWriter()
                .base("activity", "openCost", "200")
                .base("item", "gone", "1");
        GmParamPublishService service = service(writer, new FakeParams(NOW),
                new ArrayList<String>(), List.of());

        GmParamPublishView view = service.publish("ops", "params.jsonl",
                jsonl(row("activity", "openCost", "200")), "", true, false, false, true);

        assertFalse(view.applied(), "试运行不写库");
        assertEquals(1, view.deleted(), "但要把「将要删掉几条」算出来给人看");
        assertEquals(List.of("item.gone"), view.deletedKeys(), "删键不可逆，名单必须先看到");
        assertEquals(0, writer.publishCalls, "试运行不能调写入侧");
    }

    @Test
    public void pruneFalseKeepsExtraKeys() throws IOException {
        FakeWriter writer = new FakeWriter()
                .base("activity", "openCost", "200")
                .base("item", "keepMe", "1");
        GmParamPublishService service = service(writer, new FakeParams(NOW),
                new ArrayList<String>(), List.of());

        GmParamPublishView view = service.publish("ops", "params.jsonl",
                jsonl(row("activity", "openCost", "180")), "", false, false, true, false);

        assertEquals(0, view.deleted(), "prune=false = 只 upsert，不动多余键（只传单表时用）");
        assertTrue(view.deletedKeys().isEmpty());
        assertFalse(view.prune());
        assertTrue(writer.deletedKeys.isEmpty());
        assertEquals("180", writer.currentBase("dev")
                .get(ConfigParamBaseWriter.baseKey("activity", "openCost")));
        assertEquals("1", writer.currentBase("dev")
                .get(ConfigParamBaseWriter.baseKey("item", "keepMe")), "没被删的键要还在");
    }

    @Test
    public void onlyDeletionsStillCountAsAChange() throws IOException {
        // 文件里一个值都没变，但有键要删 —— 这也是一次真实发布，必须写库并通知。
        FakeWriter writer = new FakeWriter()
                .base("activity", "openCost", "200")
                .base("activity", "gone", "1");
        List<Map<String, String>> contexts = new ArrayList<Map<String, String>>();
        GmParamPublishService service = serviceWithCaller(writer, new FakeParams(NOW),
                (peer, context) -> {
                    contexts.add(context);
                    return "params keys=1";
                }, List.of("10.0.0.1:9000"), "");

        GmParamPublishView view = service.publish("ops", "params.jsonl",
                jsonl(row("activity", "openCost", "200")), "", false, true, false, true);

        assertTrue(view.applied());
        assertEquals(1, view.unchanged());
        assertEquals(1, view.deleted());
        assertEquals(1, writer.publishCalls, "只有删除也必须落库（否则删了但库里还在）");
        assertEquals(1, contexts.size(), "删了键必须通知游戏服重读，否则内存里还是旧值");
    }

    @Test
    public void duplicateKeysInTheSameFileAreRejected() {
        FakeWriter writer = new FakeWriter();
        GmParamPublishService service = service(writer, new FakeParams(NOW), new ArrayList<String>(), List.of());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
                service.publish("ops", "params.jsonl", jsonl(
                        row("activity", "openCost", "180"),
                        row("activity", "openCost", "200")), "", true, false));
        assertTrue(e.getMessage().contains("同一键出现了两次"), e.getMessage());
        assertEquals(0, writer.publishCalls, "被拒的请求不能写库");
    }

    @Test
    public void contentOverTheLimitIsRejected() {
        FakeWriter writer = new FakeWriter();
        GmParamPublishProperties publish = new GmParamPublishProperties(
                true, List.of(), 16L, List.of(), "", 1000L);
        GmParamPublishService service = new GmParamPublishService(
                params(), publish, writer, new FakeParams(NOW),
                (peer, context) -> "ok", () -> NOW);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
                service.publish("ops", "params.jsonl", jsonl(row("activity", "k", "v")), "", true, false));
        assertTrue(e.getMessage().contains("内容过大"), e.getMessage());
    }

    @Test
    public void pathOutsideAllowedRootsIsRejected(@TempDir Path allowed, @TempDir Path elsewhere)
            throws IOException {
        Path file = elsewhere.resolve("params.jsonl");
        Files.write(file, jsonl(row("activity", "openCost", "180")));
        FakeWriter writer = new FakeWriter();
        GmParamPublishProperties publish = new GmParamPublishProperties(
                true, List.of(allowed.toString()), null, List.of(), "", 1000L);
        GmParamPublishService service = new GmParamPublishService(
                params(), publish, writer, new FakeParams(NOW),
                (peer, context) -> "ok", () -> NOW);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.publishFile("ops", file, "", true, false));
        assertTrue(e.getMessage().contains("不在允许的根目录里"), e.getMessage());
    }

    @Test
    public void pathModeReadsAFileInsideTheAllowedRoot(@TempDir Path root) throws IOException {
        Path file = root.resolve("params.jsonl");
        Files.write(file, jsonl(row("activity", "openCost", "180")));
        FakeWriter writer = new FakeWriter().base("activity", "openCost", "200");
        GmParamPublishProperties publish = new GmParamPublishProperties(
                true, List.of(root.toString()), null, List.of(), "", 1000L);
        GmParamPublishService service = new GmParamPublishService(
                params(), publish, writer, new FakeParams(NOW),
                (peer, context) -> "ok", () -> NOW);

        GmParamPublishView view = service.publishFile("ops", file, "线上文件", false, false);

        assertTrue(view.applied());
        assertEquals(1, view.updated());
        assertTrue(view.source().endsWith("params.jsonl"), view.source());
        assertEquals(1, writer.publishedRows.size());
    }

    @Test
    public void pathModeIsDisabledWithoutAllowedRoots(@TempDir Path root) throws IOException {
        Path file = root.resolve("params.jsonl");
        Files.write(file, jsonl(row("activity", "k", "v")));
        GmParamPublishService service = service(new FakeWriter(), new FakeParams(NOW),
                new ArrayList<String>(), List.of());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.publishFile("ops", file, "", true, false));
        assertTrue(e.getMessage().contains("allowed-roots"), e.getMessage());
    }

    @Test
    public void digestIsStableForTheSameContent() {
        String digest = GmParamPublishService.sha256("{\"table\":\"a\"}".getBytes(StandardCharsets.UTF_8));
        assertEquals(64, digest.length());
        assertEquals(digest, GmParamPublishService.sha256(
                "{\"table\":\"a\"}".getBytes(StandardCharsets.UTF_8)));
        assertFalse(digest.equals(GmParamPublishService.sha256(
                "{\"table\":\"b\"}".getBytes(StandardCharsets.UTF_8))));
    }

    // ------------------------------------------------------------------ 夹具

    private static GmParamPublishService service(
            FakeWriter writer, FakeParams store, List<String> called, List<String> peers) {
        return serviceWithCaller(writer, store, (peer, context) -> {
            called.add(peer);
            return "ok";
        }, peers, "");
    }

    private static GmParamPublishService serviceWithCaller(
            FakeWriter writer, FakeParams store, GmPeerCalls.Caller caller,
            List<String> peers, String token) {
        GmParamPublishProperties publish = new GmParamPublishProperties(
                true, List.of(), null, peers, token, 1000L);
        return new GmParamPublishService(params(), publish, writer, store, caller, () -> NOW);
    }

    private static GmConfigParamProperties params() {
        return new GmConfigParamProperties(true, "dev", null, List.of());
    }

    private static String row(String table, String key, String value) {
        return "{\"table\":\"" + table + "\",\"key\":\"" + key + "\",\"value\":\"" + value + "\"}";
    }

    private static byte[] jsonl(String... lines) {
        return String.join("\n", lines).getBytes(StandardCharsets.UTF_8);
    }

    /** 内存里的 base 写入器：记录调用，不碰数据库。 */
    private static final class FakeWriter implements ConfigParamBaseWriter {

        private final Map<String, String> base = new LinkedHashMap<String, String>();

        private List<ParamEntry> publishedRows = List.of();

        private List<Ref> deletedKeys = List.of();

        private int publishCalls;

        private String operator;

        private String reason;

        private int rowsParsed;

        private long batch = 1_700_000_000_001L;

        FakeWriter base(String table, String key, String value) {
            base.put(ConfigParamBaseWriter.baseKey(table, key), value);
            return this;
        }

        @Override
        public Map<String, String> currentBase(String env) {
            return new LinkedHashMap<String, String>(base);
        }

        @Override
        public long publish(String env, List<ParamEntry> rows, List<Ref> deleteKeys,
                            String source, String digest, int rowsParsed, String operator,
                            String reason, long nowMs) {
            publishCalls++;
            publishedRows = List.copyOf(rows);
            deletedKeys = List.copyOf(deleteKeys);
            this.operator = operator;
            this.reason = reason;
            this.rowsParsed = rowsParsed;
            for (ParamEntry row : rows) {
                base.put(ConfigParamBaseWriter.baseKey(row.table(), row.key()), row.value());
            }
            for (Ref deleted : deleteKeys) {
                base.remove(deleted.id());
            }
            return batch;
        }
    }
}
