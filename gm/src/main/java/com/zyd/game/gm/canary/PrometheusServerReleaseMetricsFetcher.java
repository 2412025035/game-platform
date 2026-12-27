package com.zyd.game.gm.canary;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * 通过 Prometheus HTTP API 拉取按 {@code release_group} 聚合的服务端指标（M3 §4.2）。
 *
 * <p><b>为什么走 Prometheus 而不是直连游戏服</b>：M3 设计约定抓取侧标签优先
 * （{@code deploy/monitoring/targets/game-server.yml} 的 {@code release_group}），
 * 进程侧 {@code -Dcom.zyd.game.metrics.releaseGroup} 只是可选补充；由 Prometheus 统一做
 * 多实例聚合与窗口 {@code increase}，GM 只发固定几条 PromQL，不解析大量原始文本。
 *
 * <p><b>降级</b>：未配置地址、超时、非 2xx、响应非 success 都转成
 * {@link ServerReleaseMetricsFetcher.ServerReleaseSnapshot#empty(String)}，绝不向上抛。
 */
public final class PrometheusServerReleaseMetricsFetcher implements ServerReleaseMetricsFetcher {

    /** 与 deploy/monitoring/prometheus.yml 的 job_name 对齐。 */
    static final String JOB = "game-server";

    private static final String UNLABELED_GROUP = "unknown";

    private final String baseUrl;
    private final Duration timeout;
    private final HttpClient client;

    public PrometheusServerReleaseMetricsFetcher(String prometheusUrl, int timeoutMs) {
        String trimmed = prometheusUrl == null ? "" : prometheusUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        this.baseUrl = trimmed;
        this.timeout = Duration.ofMillis(Math.max(100, timeoutMs));
        this.client = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    @Override
    public ServerReleaseSnapshot fetch(int windowHours) {
        if (baseUrl.isEmpty()) {
            return ServerReleaseSnapshot.empty("未配置 gm.canary.prometheus-url");
        }
        int hours = windowHours <= 0 ? 24 : Math.min(windowHours, 720);
        String range = hours + "h";
        try {
            Map<String, Double> upTotal = query("count by (release_group) (up{job=\"" + JOB + "\"})");
            Map<String, Double> upUp = query("sum by (release_group) (up{job=\"" + JOB + "\"})");
            Map<String, Double> sessions = query(
                    "sum by (release_group) (game_engine_sessions_active{job=\"" + JOB + "\"})");
            Map<String, Double> inbound = query("sum by (release_group) (increase(game_engine_inbound_frames_total"
                    + "{job=\"" + JOB + "\"}[" + range + "]))");
            Map<String, Double> rejected = query("sum by (release_group) (increase(game_engine_requests_rejected_total"
                    + "{job=\"" + JOB + "\"}[" + range + "]))");
            Map<String, Double> rpcCalls = query("sum by (release_group) (increase(game_rpc_calls_total"
                    + "{job=\"" + JOB + "\"}[" + range + "]))");
            Map<String, Double> rpcFailures = query("sum by (release_group) (increase(game_rpc_call_failures_total"
                    + "{job=\"" + JOB + "\"}[" + range + "]))");
            Map<String, Double> reloadFailures = query("sum by (release_group) (increase(game_config_reload_failures_total"
                    + "{job=\"" + JOB + "\"}[" + range + "]))");
            Map<String, Double> avgRequestSeconds = query("sum by (release_group) (rate("
                    + "game_engine_request_duration_seconds_sum{job=\"" + JOB + "\"}[" + range + "])) / clamp_min("
                    + "sum by (release_group) (rate(game_engine_request_duration_seconds_count{job=\"" + JOB
                    + "\"}[" + range + "])), 1e-9)");

            TreeSet<String> groups = new TreeSet<>();
            groups.addAll(upTotal.keySet());
            groups.addAll(upUp.keySet());
            groups.addAll(sessions.keySet());
            groups.addAll(inbound.keySet());
            groups.addAll(rejected.keySet());
            groups.addAll(rpcCalls.keySet());
            groups.addAll(rpcFailures.keySet());
            groups.addAll(reloadFailures.keySet());
            groups.addAll(avgRequestSeconds.keySet());

            List<CanaryDashboardView.ServerReleaseGroupStats> rows = new ArrayList<>();
            for (String group : groups) {
                double inboundValue = inbound.getOrDefault(group, 0.0);
                double rejectedValue = rejected.getOrDefault(group, 0.0);
                double rpcCallsValue = rpcCalls.getOrDefault(group, 0.0);
                double rpcFailuresValue = rpcFailures.getOrDefault(group, 0.0);
                rows.add(new CanaryDashboardView.ServerReleaseGroupStats(group,
                        Math.round(upTotal.getOrDefault(group, 0.0)),
                        Math.round(upUp.getOrDefault(group, 0.0)),
                        Math.round(sessions.getOrDefault(group, 0.0)),
                        inboundValue,
                        rejectedValue,
                        rpcCallsValue,
                        rpcFailuresValue,
                        reloadFailures.getOrDefault(group, 0.0),
                        inboundValue > 0.0 ? rejectedValue / inboundValue : 0.0,
                        rpcCallsValue > 0.0 ? rpcFailuresValue / rpcCallsValue : 0.0,
                        avgRequestSeconds.getOrDefault(group, 0.0)));
            }
            return new ServerReleaseSnapshot(true, "", List.copyOf(rows));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ServerReleaseSnapshot.empty("拉取服务端指标被中断");
        } catch (Exception e) {
            return ServerReleaseSnapshot.empty("服务端 release_group 指标不可用：" + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : "（" + e.getMessage() + "）"));
        }
    }

    private Map<String, Double> query(String promql) throws Exception {
        String url = baseUrl + "/api/v1/query?query=" + URLEncoder.encode(promql, StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("Prometheus 返回 HTTP " + response.statusCode());
        }
        return parseVector(response.body());
    }

    /**
     * 解析 Prometheus 向量查询响应：每个 series 的 value 按 {@code release_group} 累加。
     *
     * <p>缺失 {@code release_group} 标签的序列归入 {@link #UNLABELED_GROUP}，让「忘记打标签」
     * 在看板上可见而不是被静默丢弃。
     */
    static Map<String, Double> parseVector(String body) {
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        String status = stringOr(root, "status", "");
        if (!"success".equals(status)) {
            throw new IllegalStateException("Prometheus 查询失败：status=" + status
                    + " error=" + stringOr(root, "error", ""));
        }
        Map<String, Double> result = new LinkedHashMap<>();
        JsonElement dataElement = root.get("data");
        if (dataElement == null || !dataElement.isJsonObject()) {
            return result;
        }
        JsonElement vectorElement = dataElement.getAsJsonObject().get("result");
        if (vectorElement == null || !vectorElement.isJsonArray()) {
            return result;
        }
        JsonArray vector = vectorElement.getAsJsonArray();
        for (JsonElement element : vector) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject row = element.getAsJsonObject();
            String group = UNLABELED_GROUP;
            JsonElement metricElement = row.get("metric");
            if (metricElement != null && metricElement.isJsonObject()) {
                String raw = stringOr(metricElement.getAsJsonObject(), "release_group", "").trim();
                if (!raw.isEmpty()) {
                    group = raw;
                }
            }
            double value = sampleValue(row);
            result.merge(group, value, Double::sum);
        }
        return result;
    }

    private static double sampleValue(JsonObject row) {
        JsonElement valueElement = row.get("value");
        if (valueElement == null || !valueElement.isJsonArray()) {
            return 0.0;
        }
        JsonArray pair = valueElement.getAsJsonArray();
        if (pair.size() < 2 || !pair.get(1).isJsonPrimitive()) {
            return 0.0;
        }
        String raw = pair.get(1).getAsString();
        try {
            double parsed = Double.parseDouble(raw);
            return Double.isFinite(parsed) ? parsed : 0.0;
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private static String stringOr(JsonObject object, String key, String fallback) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        try {
            return element.getAsString();
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
