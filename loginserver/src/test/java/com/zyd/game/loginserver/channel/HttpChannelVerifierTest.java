package com.zyd.game.loginserver.channel;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;
import com.zyd.game.loginserver.LoginProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 渠道校验器的失败语义：<b>每一条异常路径都必须拒绝</b>，只有「code=1 且有 thirdAccount」才放行。
 *
 * <p>用 JDK 自带的 {@link HttpServer} 做桩，不依赖外网。这些用例的价值在于
 * 「会不会把失败当成功」：返回空与返回一个猜测的账号，在客户端的表现差别就是「登录失败」与「登进别人的号」。
 */
class HttpChannelVerifierTest {

    private HttpServer server;

    private final AtomicReference<String> requestBody = new AtomicReference<>();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    /** 起一个桩端点，固定应答状态码与正文。 */
    private String stub(int status, String body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/verify", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/verify";
    }

    private HttpChannelVerifier verifier(String url) {
        LoginProperties.Endpoint endpoint = new LoginProperties.Endpoint(url, 500, 1_000, "channelID", "thirdAccount");
        return new HttpChannelVerifier(new LoginProperties.Channel(Map.of("sdk", endpoint)));
    }

    @Test
    void acceptsOnlyWhenCodeIsOneAndThirdAccountPresent() throws IOException {
        String url = stub(200, "{\"code\":1,\"data\":{\"channelID\":7,\"thirdAccount\":\"openid-1\"}}");

        Optional<ChannelIdentity> identity = verifier(url).verify("sdk", "tok");

        assertTrue(identity.isPresent());
        assertEquals(new ChannelIdentity("sdk", 7, "openid-1"), identity.get());
        assertEquals("{\"token\":\"tok\"}", requestBody.get(), "请求体只带 token，且是合法 JSON");
    }

    @Test
    void rejectsUnknownPlatformWithoutCallingAnything() {
        assertTrue(verifier("http://127.0.0.1:1/verify").verify("ckt", "tok").isEmpty(),
                "未配置的平台必须拒绝，不能回落到其它平台的端点");
    }

    @Test
    void rejectsNon2xx() throws IOException {
        String url = stub(500, "{\"code\":1,\"data\":{\"channelID\":7,\"thirdAccount\":\"openid-1\"}}");
        assertTrue(verifier(url).verify("sdk", "tok").isEmpty());
    }

    @Test
    void rejectsWhenCodeIsNotOne() throws IOException {
        String url = stub(200, "{\"code\":0,\"data\":{\"channelID\":7,\"thirdAccount\":\"openid-1\"}}");
        assertTrue(verifier(url).verify("sdk", "tok").isEmpty());
    }

    @Test
    void rejectsWhenThirdAccountIsBlank() throws IOException {
        String url = stub(200, "{\"code\":1,\"data\":{\"channelID\":7,\"thirdAccount\":\"\"}}");
        assertTrue(verifier(url).verify("sdk", "tok").isEmpty());
    }

    @Test
    void rejectsThirdAccountBeyondRpcLimit() throws IOException {
        String tooLong = "x".repeat(com.zyd.game.rpc.account.AccountResolveRequest.MAX_THIRD_ACCOUNT_BYTES + 1);
        String url = stub(200, "{\"code\":1,\"data\":{\"channelID\":7,\"thirdAccount\":\"" + tooLong + "\"}}");
        assertTrue(verifier(url).verify("sdk", "tok").isEmpty());
    }

    @Test
    void rejectsMalformedJson() throws IOException {
        String url = stub(200, "not json at all");
        assertTrue(verifier(url).verify("sdk", "tok").isEmpty());
    }

    @Test
    void rejectsWhenUnreachable() {
        // 端口 1 不可能有服务：连接失败也必须拒绝，而不是抛给调用方。
        assertTrue(verifier("http://127.0.0.1:1/verify").verify("sdk", "tok").isEmpty());
    }

    @Test
    void escapesTokenIntoValidJson() throws IOException {
        String url = stub(200, "{\"code\":1,\"data\":{\"channelID\":7,\"thirdAccount\":\"openid-1\"}}");

        verifier(url).verify("sdk", "a\"b\\c");

        assertEquals("{\"token\":\"a\\\"b\\\\c\"}", requestBody.get());
    }
}
