package com.zyd.game.gameserver.monitor;

import org.junit.After;
import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.Assert.*;

/**
 * {@code GET /metrics} 的 HTTP 契约：200 文本、405、404，以及关闭后释放端口。
 *
 * <p>用端口 0 启动真实 {@link MetricsRuntime}，因此同时覆盖 registry 渲染、JVM binder
 * 与桥接器；不依赖 MySQL/Redis，也不要求配置缓存已初始化（轮数此时为 0）。
 */
public class MetricsHttpServerTest {

    private MetricsRuntime runtime;

    @After
    public void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
        MetricsRuntime.closeCurrent();
        System.clearProperty(MetricsConfig.PORT_PROPERTY);
        System.clearProperty(MetricsConfig.BIND_ADDRESS_PROPERTY);
        System.clearProperty(MetricsConfig.RELEASE_GROUP_PROPERTY);
    }

    @Test
    public void metricsEndpointExposesPrometheusTextAndJvmMetrics() throws Exception {
        System.setProperty(MetricsConfig.PORT_PROPERTY, "0");
        runtime = MetricsRuntime.startFromSettings().orElseThrow(AssertionError::new);

        HttpResponse<String> response = get("/metrics");
        assertEquals(200, response.statusCode());
        assertTrue("content-type 应是 Prometheus 文本：" + response.headers().firstValue("content-type"),
                response.headers().firstValue("content-type").orElse("").contains("text/plain"));
        String body = response.body();
        assertTrue("应包含应用公共标签：" + body, body.contains("application=\"game-server\""));
        assertTrue("应暴露 JVM 内存指标", body.contains("jvm_memory_used_bytes"));
        assertTrue("应暴露会话 Gauge", body.contains("game_engine_sessions_active"));
        assertTrue("应暴露配置刷新轮数（未初始化时为 0）",
                body.contains("game_config_reload_rounds_total"));
        assertTrue("应暴露计数器丢弃数", body.contains("game_counter_sink_dropped_total"));
        assertFalse("未配置 release_group 时不应输出该标签（保持旧 series 不变）",
                body.contains("release_group="));
    }

    @Test
    public void metricsEndpointExposesReleaseGroupCommonTagWhenConfigured() throws Exception {
        System.setProperty(MetricsConfig.PORT_PROPERTY, "0");
        System.setProperty(MetricsConfig.RELEASE_GROUP_PROPERTY, "canary-a");
        runtime = MetricsRuntime.startFromSettings().orElseThrow(AssertionError::new);

        String body = get("/metrics").body();
        assertTrue("配置后所有指标应带 release_group 公共标签：" + body,
                body.contains("release_group=\"canary-a\""));
        String sessionLine = java.util.Arrays.stream(body.split("\n"))
                .filter(line -> line.startsWith("game_engine_sessions_active{"))
                .findFirst().orElse("");
        assertTrue("业务指标同样带 release_group：" + sessionLine,
                sessionLine.contains("application=\"game-server\"")
                        && sessionLine.contains("release_group=\"canary-a\""));
        String memoryLine = java.util.Arrays.stream(body.split("\n"))
                .filter(line -> line.startsWith("jvm_memory_used_bytes{"))
                .findFirst().orElse("");
        assertTrue("JVM 指标同样带 release_group：" + memoryLine,
                memoryLine.contains("release_group=\"canary-a\""));
    }

    @Test
    public void unknownPathIsNotFoundAndPostIsRejected() throws Exception {
        System.setProperty(MetricsConfig.PORT_PROPERTY, "0");
        runtime = MetricsRuntime.startFromSettings().orElseThrow(AssertionError::new);

        assertEquals(404, get("/nope").statusCode());

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest post = HttpRequest.newBuilder(uri("/metrics"))
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> response = client.send(post, HttpResponse.BodyHandlers.ofString());
        assertEquals(405, response.statusCode());
        assertTrue(response.headers().firstValue("allow").orElse("").contains("GET"));
    }

    @Test
    public void closeReleasesPortAndIsIdempotent() throws Exception {
        System.setProperty(MetricsConfig.PORT_PROPERTY, "0");
        runtime = MetricsRuntime.startFromSettings().orElseThrow(AssertionError::new);
        int port = runtime.port();
        assertEquals(200, get(port, "/metrics").statusCode());

        runtime.close();
        runtime.close();
        runtime = null;

        try {
            get(port, "/metrics");
            fail("关闭后端口应不可连接");
        } catch (java.net.ConnectException expected) {
            // expected
        }
    }

    private HttpResponse<String> get(String path) throws Exception {
        return get(runtime.port(), path);
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder(uri(port, path))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return uri(runtime.port(), path);
    }

    private static URI uri(int port, String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }
}
