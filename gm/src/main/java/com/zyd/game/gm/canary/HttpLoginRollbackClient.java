package com.zyd.game.gm.canary;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import com.google.gson.JsonObject;

/**
 * 用 JDK 内置 HttpClient 调用 loginserver 的登录侧回滚接口。
 */
public final class HttpLoginRollbackClient implements LoginRollbackClient {

    private final String url;
    private final Duration timeout;
    private final HttpClient client;

    public HttpLoginRollbackClient(String url, int timeoutMs) {
        this.url = url == null ? "" : url.trim();
        this.timeout = Duration.ofMillis(Math.max(100, timeoutMs));
        this.client = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    @Override
    public boolean configured() {
        return !url.isEmpty();
    }

    @Override
    public void disableCanary(Integer envId, String operator, String reason) throws Exception {
        if (!configured()) {
            throw new IOException("未配置 gm.canary.login-rollback-url");
        }
        JsonObject body = new JsonObject();
        if (envId != null) {
            body.addProperty("envId", envId);
        }
        body.addProperty("operator", operator == null ? "" : operator);
        body.addProperty("reason", reason == null ? "" : reason);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("loginserver 返回 HTTP " + response.statusCode());
        }
    }
}
