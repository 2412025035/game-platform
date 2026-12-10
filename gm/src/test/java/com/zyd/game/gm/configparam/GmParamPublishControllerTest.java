package com.zyd.game.gm.configparam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.web.server.ResponseStatusException;

import com.zyd.game.config.params.ParamEntry;
import com.zyd.game.misc.configparam.publish.ConfigParamBaseWriter;

/**
 * 发布接口的边界：来源二选一、操作员来自认证会话、失败映射（400 / 503）。
 *
 * <p>直接调控制器方法而不是走 MockMvc（与 {@code GmConfigParamControllerTest} 同一条理由：
 * Spring Boot 4.2 的 starter-test 不再随附 {@code @AutoConfigureMockMvc}，
 * 真实 HTTP 面由 {@code GmApplicationTest} 用真端口覆盖）。
 */
class GmParamPublishControllerTest {

    private static final long NOW = 1_700_000_000_000L;

    @Test
    void uploadPublishesFromTheAuthenticatedOperator() throws IOException {
        Recorder writer = new Recorder();
        GmParamPublishController controller = controller(writer, List.of(), List.of());

        GmParamPublishView view = controller.publish(file("params.jsonl",
                        "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":\"180\"}"),
                null, "救火", false, false, false, true, alice());

        assertTrue(view.applied());
        assertEquals("alice", writer.operator, "操作员必须来自认证会话");
        assertEquals("救火", writer.reason);
    }

    @Test
    void pathAndFileTogetherIsBadRequest() throws IOException {
        GmParamPublishController controller = controller(new Recorder(), List.of(), List.of());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
                controller.publish(file("params.jsonl", "{}"), "C:\\tmp\\params.jsonl",
                        "", true, false, false, true, alice()));
        assertTrue(e.getMessage().contains("只能给一个"), e.getMessage());
    }

    @Test
    void neitherSourceIsBadRequest() {
        GmParamPublishController controller = controller(new Recorder(), List.of(), List.of());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
                controller.publish(null, "  ", "", true, false, false, true, alice()));
        assertTrue(e.getMessage().contains("file") && e.getMessage().contains("path"), e.getMessage());
    }

    @Test
    void anonymousIsForbidden() throws IOException {
        GmParamPublishController controller = controller(new Recorder(), List.of(), List.of());
        AnonymousAuthenticationToken anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));

        ResponseStatusException e = assertThrows(ResponseStatusException.class, () ->
                controller.publish(file("params.jsonl", "{}"), null, "", true, false, false, true, anonymous));
        assertEquals(403, e.getStatusCode().value());
    }

    @Test
    void badSnapshotMapsTo400() {
        GmParamPublishController controller = controller(new Recorder(), List.of(), List.of());
        MockMultipartFile bad = new MockMultipartFile("file", "params.jsonl",
                "text/plain", "not json".getBytes(StandardCharsets.UTF_8));

        ResponseEntity<Map<String, String>> response = controller.badFile(
                new IOException("params.jsonl 第 1 行不是合法 JSON：not json"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("BAD_SNAPSHOT", response.getBody().get("reason"));
        assertTrue(bad.getSize() > 0);
    }

    @Test
    void storeFailureMapsTo503() {
        GmParamPublishController controller = controller(new Recorder(), List.of(), List.of());

        ResponseEntity<Map<String, String>> response = controller.unavailable(
                new IllegalStateException("写库失败"));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertEquals("PUBLISH_FAILED", response.getBody().get("reason"));
    }

    @Test
    void pathModeReadsAFileInsideTheAllowedRoot(@TempDir Path root) throws IOException {
        Path file = root.resolve("params.jsonl");
        Files.writeString(file, "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":\"180\"}",
                StandardCharsets.UTF_8);
        Recorder writer = new Recorder().base("activity", "openCost", "200");
        GmParamPublishController controller = controller(writer, List.of(root.toString()), List.of());

        GmParamPublishView view = controller.publish(null, file.toString(), "线上文件", false, false, false, true, alice());

        assertTrue(view.applied());
        assertEquals(1, writer.publishedRows.size());
        assertTrue(view.source().endsWith("params.jsonl"), view.source());
    }

    // ------------------------------------------------------------------ 夹具

    private static GmParamPublishController controller(
            Recorder writer, List<String> allowedRoots, List<String> peers) {
        GmConfigParamProperties params =
                new GmConfigParamProperties(true, "dev", null, List.of());
        GmParamPublishProperties publish = new GmParamPublishProperties(
                true, allowedRoots, null, peers, "", 1000L);
        GmParamPublishService service = new GmParamPublishService(
                params, publish, writer, new FakeParams(NOW), (peer, context) -> "ok", () -> NOW);
        return new GmParamPublishController(service);
    }

    private static MockMultipartFile file(String name, String content) {
        return new MockMultipartFile("file", name, "text/plain", content.getBytes(StandardCharsets.UTF_8));
    }

    private static UsernamePasswordAuthenticationToken alice() {
        return new UsernamePasswordAuthenticationToken("alice", "n/a",
                AuthorityUtils.createAuthorityList("ROLE_GM_OPERATOR"));
    }

    /** 记录写入调用的最小写入器。 */
    private static final class Recorder implements ConfigParamBaseWriter {

        private final Map<String, String> base = new java.util.LinkedHashMap<String, String>();

        private List<ParamEntry> publishedRows = new ArrayList<ParamEntry>();

        private String operator;

        private String reason;

        Recorder base(String table, String key, String value) {
            base.put(ConfigParamBaseWriter.baseKey(table, key), value);
            return this;
        }

        @Override
        public Map<String, String> currentBase(String env) {
            return new java.util.LinkedHashMap<String, String>(base);
        }

        @Override
        public long publish(String env, List<ParamEntry> rows, List<Ref> deleteKeys, String source, String digest,
                            int rowsParsed, String operator, String reason, long nowMs) {
            this.publishedRows = new ArrayList<ParamEntry>(rows);
            this.operator = operator;
            this.reason = reason;
            return nowMs;
        }
    }
}
