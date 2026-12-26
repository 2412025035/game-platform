package com.zyd.game.gm.canary;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * 通过 loginserver 的 {@code GET /internal/metrics/groups} 拉取按组指标。
 *
 * <p>超时、非 2xx、解析失败都转成 {@link LoginMetricsFetcher.LoginMetricsSnapshot#empty}，
 * 由看板展示「不可用」而不是让整个看板 500。
 */
public final class HttpLoginMetricsFetcher implements LoginMetricsFetcher {

    private final String url;
    private final Duration timeout;
    private final HttpClient client;

    public HttpLoginMetricsFetcher(String url, int timeoutMs) {
        this.url = url == null ? "" : url.trim();
        this.timeout = Duration.ofMillis(Math.max(100, timeoutMs));
        this.client = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    @Override
    public LoginMetricsSnapshot fetch() {
        if (url.isEmpty()) {
            return LoginMetricsSnapshot.empty("未配置 gm.canary.login-metrics-url");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(timeout)
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                return LoginMetricsSnapshot.empty("loginserver 返回 HTTP " + response.statusCode());
            }
            return parse(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return LoginMetricsSnapshot.empty("拉取登录指标被中断");
        } catch (Exception e) {
            return LoginMetricsSnapshot.empty("登录指标不可用：" + e.getClass().getSimpleName());
        }
    }

    /** 解析 loginserver 的 {@code InternalMetricsView} JSON（容错缺字段）。 */
    static LoginMetricsSnapshot parse(String body) {
        try {
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            List<CanaryDashboardView.LoginGroupStats> loginGroups = new ArrayList<>();
            List<CanaryDashboardView.ClientMetricGroup> clientMetrics = new ArrayList<>();
            JsonArray environments = array(root, "environments");
            for (JsonElement envElement : environments) {
                if (!envElement.isJsonObject()) {
                    continue;
                }
                JsonObject env = envElement.getAsJsonObject();
                int envId = (int) longValue(env, "envId", 0L);
                JsonObject snapshot = object(env, "snapshot");
                if (snapshot == null) {
                    continue;
                }
                for (JsonElement element : array(snapshot, "loginGroups")) {
                    if (!element.isJsonObject()) {
                        continue;
                    }
                    JsonObject row = element.getAsJsonObject();
                    loginGroups.add(new CanaryDashboardView.LoginGroupStats(envId,
                            string(row, "canaryGroup", "default"),
                            longValue(row, "zoneListTotal", 0L),
                            longValue(row, "zoneListFailed", 0L),
                            doubleValue(row, "zoneListFailureRate"),
                            longValue(row, "chooseTotal", 0L),
                            longValue(row, "chooseOk", 0L),
                            longValue(row, "chooseRejected", 0L),
                            longValue(row, "chooseFailed", 0L),
                            doubleValue(row, "chooseFailureRate"),
                            longMap(row, "rejectedReasons"),
                            longMap(row, "failedReasons")));
                }
                for (JsonElement element : array(snapshot, "clientMetrics")) {
                    if (!element.isJsonObject()) {
                        continue;
                    }
                    JsonObject row = element.getAsJsonObject();
                    clientMetrics.add(new CanaryDashboardView.ClientMetricGroup(envId,
                            string(row, "canaryGroup", "default"),
                            string(row, "assetGroup", "default"),
                            string(row, "shellBuildId", ""),
                            longValue(row, "reports", 0L),
                            longMap(row, "counters"),
                            longMap(row, "scenarios"),
                            stringMap(row, "appBuildIds")));
                }
            }
            return new LoginMetricsSnapshot(true, "", List.copyOf(loginGroups), List.copyOf(clientMetrics));
        } catch (RuntimeException e) {
            return LoginMetricsSnapshot.empty("解析登录指标失败：" + e.getClass().getSimpleName());
        }
    }

    private static JsonObject object(JsonObject parent, String key) {
        JsonElement element = parent.get(key);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static JsonArray array(JsonObject parent, String key) {
        JsonElement element = parent.get(key);
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : new JsonArray();
    }

    private static String string(JsonObject object, String key, String fallback) {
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

    private static long longValue(JsonObject object, String key, long fallback) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        try {
            return element.getAsLong();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static double doubleValue(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) {
            return 0.0;
        }
        try {
            return element.getAsDouble();
        } catch (RuntimeException e) {
            return 0.0;
        }
    }

    private static Map<String, Long> longMap(JsonObject parent, String key) {
        JsonObject object = object(parent, key);
        if (object == null) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            try {
                result.put(entry.getKey(), entry.getValue().getAsLong());
            } catch (RuntimeException e) {
                // 忽略坏值，保留其余统计
            }
        }
        return Map.copyOf(result);
    }

    private static Map<String, String> stringMap(JsonObject parent, String key) {
        JsonObject object = object(parent, key);
        if (object == null) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            try {
                result.put(entry.getKey(), entry.getValue().getAsString());
            } catch (RuntimeException e) {
                // 忽略坏值
            }
        }
        return Map.copyOf(result);
    }
}
