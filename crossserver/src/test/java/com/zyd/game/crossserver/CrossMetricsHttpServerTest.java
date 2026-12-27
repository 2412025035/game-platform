package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.junit.Test;

import io.micrometer.core.instrument.Counter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

/** 跨服指标出口：只读 {@code GET /metrics}，端口 0 由系统分配。 */
public class CrossMetricsHttpServerTest {

    @Test
    public void servesPrometheusTextAndRejectsOtherMethodsAndPaths() throws Exception {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        Counter.builder("crossserver.room.created").tag("roomType", "doudizhu").register(registry).increment();

        try (CrossMetricsHttpServer server = CrossMetricsHttpServer.start("127.0.0.1", 0, registry)) {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            URI base = URI.create("http://127.0.0.1:" + server.port());

            HttpResponse<String> ok = client.send(HttpRequest.newBuilder(base.resolve("/metrics")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, ok.statusCode());
            assertTrue(ok.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"));
            assertTrue("应导出 Prometheus 文本：" + ok.body(),
                    ok.body().contains("crossserver_room_total"));
            assertTrue(ok.body().contains("roomType=\"doudizhu\""));

            HttpResponse<String> post = client.send(HttpRequest.newBuilder(base.resolve("/metrics"))
                            .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(405, post.statusCode());

            HttpResponse<String> other = client.send(HttpRequest.newBuilder(base.resolve("/other")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(404, other.statusCode());
        }
    }
}
