package com.zyd.game.gm.canary;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M3 §4.2 服务端 {@code release_group} 维度统计：Prometheus 查询与按组聚合。
 */
class PrometheusServerReleaseMetricsFetcherTest {

    @Test
    void parseVectorSumsByReleaseGroupAndKeepsUnknownLabelVisible() {
        String json = "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":["
                + "{\"metric\":{\"release_group\":\"canary-a\"},\"value\":[1700000000,\"2\"]},"
                + "{\"metric\":{\"release_group\":\"canary-a\"},\"value\":[1700000000,\"3\"]},"
                + "{\"metric\":{},\"value\":[1700000000,\"7\"]},"
                + "{\"metric\":{\"release_group\":\"default\"},\"value\":[1700000000,\"NaN\"]}]}}";
        Map<String, Double> parsed = PrometheusServerReleaseMetricsFetcher.parseVector(json);
        assertEquals(5.0, parsed.get("canary-a"), 1e-9);
        assertEquals(7.0, parsed.get("unknown"), 1e-9);
        assertEquals(0.0, parsed.get("default"), 1e-9);
    }

    @Test
    void parseVectorRejectsPrometheusErrorStatus() {
        try {
            PrometheusServerReleaseMetricsFetcher.parseVector("{\"status\":\"error\",\"error\":\"bad query\"}");
            org.junit.jupiter.api.Assertions.fail("非 success 响应必须抛出以便降级");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("bad query"));
        }
    }

    @Test
    void fetchAggregatesPrometheusVectorsIntoReleaseGroupStats() throws Exception {
        List<String> queries = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/query", exchange -> {
            String rawQuery = exchange.getRequestURI().getRawQuery();
            String promql = URLDecoder.decode(rawQuery == null ? "" : rawQuery.replaceFirst("^query=", ""),
                    StandardCharsets.UTF_8);
            queries.add(promql);
            String response;
            if (promql.startsWith("count by")) {
                response = vector(pair("default", 2), pair("canary-a", 1));
            } else if (promql.startsWith("sum by (release_group) (up")) {
                response = vector(pair("default", 2), pair("canary-a", 0));
            } else if (promql.contains("game_engine_sessions_active")) {
                response = vector(pair("default", 10), pair("canary-a", 4));
            } else if (promql.contains("game_engine_inbound_frames_total")) {
                response = vector(pair("default", 100), pair("canary-a", 50));
            } else if (promql.contains("game_engine_requests_rejected_total")) {
                response = vector(pair("default", 5), pair("canary-a", 2));
            } else if (promql.contains("game_rpc_call_failures_total")) {
                response = vector(pair("default", 2), pair("canary-a", 4));
            } else if (promql.contains("game_rpc_calls_total")) {
                response = vector(pair("default", 200), pair("canary-a", 40));
            } else if (promql.contains("game_config_reload_failures_total")) {
                response = vector(pair("default", 0), pair("canary-a", 1));
            } else if (promql.contains("game_engine_request_duration_seconds_sum")) {
                response = vector(pair("default", 0.01), pair("canary-a", 0.05));
            } else {
                response = vector();
            }
            writeJson(exchange, 200, response);
        });
        server.start();
        try {
            PrometheusServerReleaseMetricsFetcher fetcher = new PrometheusServerReleaseMetricsFetcher(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/", 1_000);
            ServerReleaseMetricsFetcher.ServerReleaseSnapshot snapshot = fetcher.fetch(12);

            assertTrue(snapshot.available(), snapshot.error());
            assertTrue(snapshot.error().isEmpty());
            assertEquals(2, snapshot.groups().size());
            CanaryDashboardView.ServerReleaseGroupStats defaults = find(snapshot.groups(), "default");
            assertEquals(2L, defaults.instancesTotal());
            assertEquals(2L, defaults.instancesUp());
            assertEquals(10L, defaults.activeSessions());
            assertEquals(100.0, defaults.inboundFrames(), 1e-9);
            assertEquals(5.0, defaults.requestsRejected(), 1e-9);
            assertEquals(200.0, defaults.rpcCalls(), 1e-9);
            assertEquals(2.0, defaults.rpcFailures(), 1e-9);
            assertEquals(0.0, defaults.configReloadFailures(), 1e-9);
            assertEquals(0.05, defaults.rejectRate(), 1e-9);
            assertEquals(0.01, defaults.rpcFailureRate(), 1e-9);
            assertEquals(0.01, defaults.averageRequestSeconds(), 1e-9);

            CanaryDashboardView.ServerReleaseGroupStats canary = find(snapshot.groups(), "canary-a");
            assertEquals(1L, canary.instancesTotal());
            assertEquals(0L, canary.instancesUp());
            assertEquals(4L, canary.activeSessions());
            assertEquals(0.04, canary.rejectRate(), 1e-9);
            assertEquals(0.1, canary.rpcFailureRate(), 1e-9);
            assertEquals(1.0, canary.configReloadFailures(), 1e-9);
            assertEquals(0.05, canary.averageRequestSeconds(), 1e-9);

            assertTrue(queries.stream().anyMatch(q -> q.contains("[12h]")), "窗口小时数应进入 PromQL：" + queries);
            assertTrue(queries.stream().allMatch(q -> q.contains("job=\"game-server\"")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unconfiguredUrlDegrades() {
        PrometheusServerReleaseMetricsFetcher fetcher = new PrometheusServerReleaseMetricsFetcher("", 500);
        ServerReleaseMetricsFetcher.ServerReleaseSnapshot snapshot = fetcher.fetch(24);
        assertFalse(snapshot.available());
        assertTrue(snapshot.error().contains("未配置"));
        assertTrue(snapshot.groups().isEmpty());
    }

    @Test
    void httpErrorDegradesWithoutThrowing() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/query", exchange -> writeJson(exchange, 500, "boom"));
        server.start();
        try {
            PrometheusServerReleaseMetricsFetcher fetcher = new PrometheusServerReleaseMetricsFetcher(
                    "http://127.0.0.1:" + server.getAddress().getPort(), 1_000);
            ServerReleaseMetricsFetcher.ServerReleaseSnapshot snapshot = fetcher.fetch(24);
            assertFalse(snapshot.available());
            assertTrue(snapshot.error().contains("HTTP 500"), snapshot.error());
            assertTrue(snapshot.groups().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    private static CanaryDashboardView.ServerReleaseGroupStats find(
            List<CanaryDashboardView.ServerReleaseGroupStats> groups, String name) {
        return groups.stream().filter(row -> row.releaseGroup().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("缺少发布组：" + name));
    }

    private static Pair pair(String group, double value) {
        return new Pair(group, value);
    }

    private static String vector(Pair... pairs) {
        StringBuilder json = new StringBuilder("{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[");
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) {
                json.append(',');
            }
            Pair pair = pairs[i];
            json.append("{\"metric\":");
            if (pair.group == null) {
                json.append("{}");
            } else {
                json.append("{\"release_group\":\"").append(pair.group).append("\"}");
            }
            json.append(",\"value\":[1700000000,\"").append(pair.value).append("\"]}");
        }
        json.append("]}}");
        return json.toString();
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        } finally {
            exchange.close();
        }
    }

    private record Pair(String group, double value) {
    }
}
