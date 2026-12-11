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
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                return Optional.empty();
            }
            return parse(platform, response.body(), endpoint);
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
     * 这里只做最小解析（不引 JSON 库），因为网关只关心三个值。
     */
    private static Optional<ChannelIdentity> parse(String platform, String body,
                                                   LoginProperties.Endpoint endpoint) {
        if (body == null) {
            return Optional.empty();
        }
        Integer code = intField(body, "code");
        if (code == null || code != 1) {
            return Optional.empty();
        }
        String data = objectField(body, "data");
        if (data == null) {
            return Optional.empty();
        }
        Integer channelId = intField(data, endpoint.channelIdField());
        String thirdAccount = stringField(data, endpoint.thirdAccountField());
        if (channelId == null || thirdAccount == null || thirdAccount.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new ChannelIdentity(platform, channelId, thirdAccount));
    }

    private static Integer intField(String json, String name) {
        String raw = scalarField(json, name);
        if (raw == null) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String stringField(String json, String name) {
        String raw = scalarField(json, name);
        if (raw == null || !raw.trim().startsWith("\"")) {
            return null;
        }
        return unquote(raw.trim());
    }

    /** 取 {@code "name": value} 的值（值可以是数字、字符串或对象，返回原文）。 */
    private static String scalarField(String json, String name) {
        int index = json.indexOf("\"" + name + "\"");
        if (index < 0) {
            return null;
        }
        int colon = json.indexOf(':', index + name.length() + 2);
        if (colon < 0) {
            return null;
        }
        return valueAt(json, colon + 1);
    }

    /** 取对象字段的内容（不含最外层花括号）。 */
    private static String objectField(String json, String name) {
        String raw = scalarField(json, name);
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("{")) {
            return null;
        }
        return trimmed.substring(1, trimmed.length() - 1);
    }

    private static String valueAt(String json, int start) {
        int i = start;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        if (i >= json.length()) {
            return null;
        }
        char first = json.charAt(i);
        if (first == '"') {
            StringBuilder value = new StringBuilder("\"");
            i++;
            boolean escaped = false;
            while (i < json.length()) {
                char c = json.charAt(i);
                if (escaped) {
                    value.append('\\').append(c);
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    return value.append('"').toString();
                } else {
                    value.append(c);
                }
                i++;
            }
            return null;
        }
        if (first == '{' || first == '[') {
            int depth = 0;
            for (int j = i; j < json.length(); j++) {
                char c = json.charAt(j);
                if (c == '{' || c == '[') {
                    depth++;
                } else if (c == '}' || c == ']') {
                    depth--;
                    if (depth == 0) {
                        return json.substring(i, j + 1);
                    }
                }
            }
            return null;
        }
        int end = i;
        while (end < json.length() && ",}]".indexOf(json.charAt(end)) < 0) {
            end++;
        }
        return json.substring(i, end).trim();
    }

    private static String unquote(String quoted) {
        StringBuilder out = new StringBuilder(quoted.length());
        for (int i = 1; i < quoted.length() - 1; i++) {
            char c = quoted.charAt(i);
            if (c == '\\' && i + 1 < quoted.length() - 1) {
                char next = quoted.charAt(++i);
                out.append(switch (next) {
                    case 'n' -> '\n';
                    case 't' -> '\t';
                    case 'r' -> '\r';
                    case 'b' -> '\b';
                    case 'f' -> '\f';
                    default -> next;
                });
            } else {
                out.append(c);
            }
        }
        return out.toString();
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
