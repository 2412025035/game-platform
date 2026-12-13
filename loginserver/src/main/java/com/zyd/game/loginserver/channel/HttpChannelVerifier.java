package com.zyd.game.loginserver.channel;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import com.zyd.game.loginserver.LoginProperties;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 真实渠道校验器：把渠道 token 交给各平台的验签端点，按应答判断身份。
 *
 * <p><b>fail-closed 的五条路径</b>（任何一条都返回空，绝不放行）：
 * <ol>
 *   <li>平台未配置端点；</li>
 *   <li>HTTP 非 2xx、连接失败、超时；</li>
 *   <li>应答不是约定的 JSON 形状；</li>
 *   <li>{@code code != 1}；</li>
 *   <li>{@code thirdAccount} 为空。</li>
 * </ol>
 *
 * <p><b>为什么不重试</b>：验签是幂等只读的，但重试会让一次超时变成两次等待，
 * 客户端已经在等登录结果；失败让客户端重新发起一次完整登录更清楚。
 *
 * <p><b>不记录 token</b>：异常信息只带平台名与状态，{@link #toString()} 也不含配置里的地址。
 *
 * <p><b>并发</b>：{@link HttpClient} 线程安全，本类无状态，可并发使用。
 */
public final class HttpChannelVerifier implements ChannelVerifier {

    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();

    private final Map<String, LoginProperties.Endpoint> endpoints;
    private final HttpClient http;

    /**
     * @param channel 渠道配置（平台 → 端点）
     */
    public HttpChannelVerifier(LoginProperties.Channel channel) {
        this(channel, HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(shortestConnectTimeout(channel)))
                .build());
    }

    /** 供用例注入桩客户端。 */
    HttpChannelVerifier(LoginProperties.Channel channel, HttpClient http) {
        this.endpoints = channel == null ? Map.of() : channel.platforms();
        this.http = http;
    }

    @Override
    public Optional<ChannelIdentity> verify(String platform, String token) {
        if (platform == null || token == null || token.isBlank()) {
            return Optional.empty();
        }
        LoginProperties.Endpoint endpoint = endpoints.get(platform);
        if (endpoint == null) {
            return Optional.empty();
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint.url()))
                    .timeout(Duration.ofMillis(endpoint.readTimeoutMs()))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"token\":\"" + jsonEscape(token) + "\"}", StandardCharsets.UTF_8))
                    .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() / 100 != 2 || response.body().length > MAX_RESPONSE_BYTES) {
                return Optional.empty();
            }
            return parse(platform, new String(response.body(), StandardCharsets.UTF_8), endpoint);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            // 连不上 / 超时 / JSON 非法：一律拒绝，不猜测账号。
            return Optional.empty();
        }
    }

    /**
     * 解析验签应答：{@code {"code":1,"data":{"channelID":N,"thirdAccount":"..."}}}。
     * 使用 Jackson 树模型并禁止重复字段，避免字符串搜索把嵌套位置或重复键误当成功应答。
     */
    private static Optional<ChannelIdentity> parse(String platform, String body,
                                                   LoginProperties.Endpoint endpoint) {
        if (body == null || body.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = JSON.readTree(body);
            JsonNode code = root.path("code");
            JsonNode data = root.path("data");
            if (!code.isIntegralNumber() || code.asInt() != 1 || !data.isObject()) {
                return Optional.empty();
            }
            JsonNode channelId = data.get(endpoint.channelIdField());
            JsonNode thirdAccount = data.get(endpoint.thirdAccountField());
            if (channelId == null || !channelId.isIntegralNumber() || !channelId.canConvertToInt()
                    || thirdAccount == null || !thirdAccount.isTextual()
                    || thirdAccount.asText().isBlank()
                    || thirdAccount.asText().getBytes(StandardCharsets.UTF_8).length
                            > com.zyd.game.rpc.account.AccountResolveRequest.MAX_THIRD_ACCOUNT_BYTES) {
                return Optional.empty();
            }
            return Optional.of(new ChannelIdentity(platform, channelId.asInt(), thirdAccount.asText()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static String jsonEscape(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static long shortestConnectTimeout(LoginProperties.Channel channel) {
        int min = 2_000;
        if (channel != null) {
            for (LoginProperties.Endpoint endpoint : channel.platforms().values()) {
                min = Math.min(min, endpoint.connectTimeoutMs());
            }
        }
        return min;
    }

    @Override
    public String toString() {
        return "HttpChannelVerifier[platforms=" + endpoints.keySet() + "]";
    }
}
