package com.zyd.game.windowbench.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

/**
 * 压测端的 {@code wss} 支持：<b>地址与 TLS 上下文必须一致</b>，且真的走 TLS。
 *
 * <h2>为什么单独一个文件而不是加进 {@code WebSocketTransportTest}</h2>
 * {@code WebSocketTransportTest} 守的是明文链路的常规行为；TLS 还要起 {@code SslHandler}、
 * 用自签证书测试样例、并断言"握手之前的那几个字节"。两件事混在一个文件里会互相拖慢，
 * 失败时也不容易一眼看出是链路问题还是证书问题。
 *
 * <h2>为什么不去压一条真实的 wss 链路</h2>
 * 那需要一份服务端证书，而压测端没有（也不该有）证书测试样例 —— 证书测试样例在 engine 的测试树里
 * （{@code TlsTestFixture}），而本模块对 engine 只有 {@code test} 作用域的<b>主 jar</b> 依赖，
 * 拿不到它的测试类（engine 不发布 test-jar）。所以这里守三件<b>压测端自己</b>能守的事：
 * <ul>
 * <li><b>配置一致性</b>：{@code wss://} 没给上下文、或 {@code ws://} 给了上下文 —— 都必须
 * <b>直接失败</b>。前者是"以为压的是加密链路、其实在压明文"的来源（默认关闭加密的代价就是
 * 必须显式开启，而写错方向必须可见）；</li>
 * <li><b>出口真的是 TLS</b>：用裸 {@code ServerSocket} 接住第一条记录，断言它是
 * {@code ClientHello}（0x16 03 01 …）。若 {@code SslHandler} 没插进管线，第一个字节会是
 * {@code 'G'}（{@code GET /ws}）。</li>
 * <li><b>入口真的经过 TLS</b>（这条才守得住"插在哪儿"）：服务端<b>回一个明文 HTTP 101</b>。
 * TLS 正确时它被 {@code SslHandler} 当成非法记录拒掉；若 {@code SslHandler} 被插到了 HTTP
 * 编解码器<b>之后</b>（{@code addLast}），这段明文会被 {@code HttpClientCodec} 解析并交给
 * 握手器，失败原因就从"TLS 层拒绝"变成 {@code WebSocketHandshakeException} —— 也就是
 * TLS 被绕过了。实测（2026-10-14）：把 {@code addFirst} 改成 {@code addLast}，
 * 只有这一条会失败。</li>
 * </ul>
 * 服务端侧的"TLS 端点真的能回包"由 engine 的 {@code TlsTransportRoundTripTest} 覆盖
 * （JSSE 客户端 + 真实往返），两侧合起来才是一条完整的加密链路。
 *
 * <h2>并发约定</h2>
 * 每个用例各自建工厂并在 {@code finally} 里 {@link WebSocketTransport.Factory#close()}；
 * 读字节的线程是 daemon 且被 {@code join} 等过，不会跨用例残留。
 */
public class WebSocketTransportTlsTest {

    private static final int WAIT_MS = 5000;

    /** {@code wss://} 却没给 TLS 上下文 → 必须失败，不能静默退回明文。 */
    @Test(timeout = 30_000L)
    public void wssWithoutSslContextFailsVisibly() throws Exception {
        WebSocketTransport.Factory factory = new WebSocketTransport.Factory(1);
        try {
            factory.open(URI.create("wss://127.0.0.1:1/ws"), (bytes, offset, length) -> { });
            fail("目标是 wss:// 但没给 TLS 上下文时必须抛异常，而不是静默压一条明文链路");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指明该怎么办：" + e.getMessage(),
                    e.getMessage().contains("withSslContext"));
        } finally {
            factory.close();
        }
    }

    /** 给了 TLS 上下文但地址是明文 {@code ws://} → 必须失败（两者矛盾会让人误以为在压加密链路）。 */
    @Test(timeout = 30_000L)
    public void sslContextWithPlainWsUriFailsVisibly() throws Exception {
        WebSocketTransport.Factory factory = new WebSocketTransport.Factory(1)
                .withSslContext(WebSocketTransport.Factory.insecureClientContext());
        try {
            factory.open(URI.create("ws://127.0.0.1:1/ws"), (bytes, offset, length) -> { });
            fail("给了 TLS 上下文但地址是 ws:// 时必须抛异常");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指出地址与上下文矛盾：" + e.getMessage(),
                    e.getMessage().contains("wss://"));
        } finally {
            factory.close();
        }
    }

    /**
     * {@code wss} 客户端在线上发的第一条记录必须是 TLS 握手。
     * <p>
     * 服务端是裸 {@code ServerSocket}：它只接住字节、不回任何东西，所以 {@code open} 必然
     * 以握手超时收场 —— 本用例只关心"客户端开口第一句是 TLS 还是明文 HTTP"。
     */
    @Test(timeout = 30_000L)
    public void wssClientStartsWithATlsHandshakeRecord() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            byte[] firstRecord = new byte[6];
            AtomicReference<Throwable> readerFailure = new AtomicReference<Throwable>();
            Thread reader = new Thread(() -> {
                try (Socket accepted = server.accept()) {
                    accepted.setSoTimeout(WAIT_MS);
                    readFully(accepted.getInputStream(), firstRecord);
                } catch (Throwable t) {
                    readerFailure.set(t);
                }
            }, "wss-client-hello-reader");
            reader.setDaemon(true);
            reader.start();

            WebSocketTransport.Factory factory = new WebSocketTransport.Factory(
                    URI.create("wss://127.0.0.1:" + server.getLocalPort() + "/ws"), 1)
                    .withSslContext(WebSocketTransport.Factory.insecureClientContext())
                    .withHandshakeTimeout(Duration.ofMillis(1500));
            try {
                factory.open((bytes, offset, length) -> { });
                fail("对端是裸 socket、永远不回 TLS 握手时必须超时");
            } catch (Exception expected) {
                // 期望路径：TLS 握手永远完不成 → 超时
            } finally {
                factory.close();
            }
            reader.join(10_000);
            if (readerFailure.get() != null) {
                throw new AssertionError("读取客户端首条记录失败", readerFailure.get());
            }
            assertEquals("wss 客户端的第一个字节必须是 TLS 握手记录（0x16）——"
                            + "若是 'G'(0x47) 说明它在发明文 HTTP，SslHandler 没插进管线",
                    0x16, firstRecord[0] & 0xFF);
            assertEquals("TLS 记录的主版本号必须是 3", 0x03, firstRecord[1] & 0xFF);
            assertEquals("握手消息类型 1 = ClientHello", 0x01, firstRecord[5] & 0xFF);
        }
    }

    /**
     * <b>TLS 不能被绕过</b>：服务端用<b>明文</b>回一个 WebSocket 101 握手响应，
     * {@code wss} 客户端必须<b>在 TLS 层</b>拒掉它，而不是把它当 HTTP 处理。
     * <p>
     * 这条是唯一能抓住 {@code SslHandler} <b>插错位置</b>的用例。若它被插到 HTTP 编解码器
     * <b>之后</b>（{@code addLast}），这段明文会被 {@code HttpClientCodec} 解析并交给握手器 ——
     * 于是失败原因变成 {@code WebSocketHandshakeException}（明文响应里不可能有正确的
     * {@code Sec-WebSocket-Accept}：真正的 key 在加密的 ClientHello 里，裸服务端根本读不到），
     * 而不是 {@code SSLException}。判据取"失败原因必须是 TLS 层的拒绝"，两种插法下不会混淆。
     * <p>
     * 实测（2026-10-14）：把 {@code addFirst} 改成 {@code addLast}，只有这一条会失败
     * （"出口是 TLS"那条仍然通过 —— {@code SslHandler} 的写是朝管线头部走的，
     * 所以它的位置错了也照样能发出 ClientHello）。
     */
    @Test(timeout = 30_000L)
    public void plaintextHandshakeResponseIsRejectedAtTlsLayer() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            AtomicReference<Throwable> serverFailure = new AtomicReference<Throwable>();
            Thread responder = new Thread(() -> {
                try (Socket accepted = server.accept()) {
                    accepted.setSoTimeout(WAIT_MS);
                    // 故意用明文回一个 101：正确实现下它连 HTTP 编解码器都到不了。
                    String response = "HTTP/1.1 101 Switching Protocols\r\n"
                            + "Upgrade: websocket\r\n"
                            + "Connection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n";
                    accepted.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
                    accepted.getOutputStream().flush();
                    Thread.sleep(500);
                } catch (Throwable t) {
                    serverFailure.set(t);
                }
            }, "plaintext-ws-responder");
            responder.setDaemon(true);
            responder.start();

            WebSocketTransport.Factory factory = new WebSocketTransport.Factory(
                    URI.create("wss://127.0.0.1:" + server.getLocalPort() + "/ws"), 1)
                    .withSslContext(WebSocketTransport.Factory.insecureClientContext())
                    .withHandshakeTimeout(Duration.ofMillis(3000));
            try {
                factory.open((bytes, offset, length) -> { });
                fail("wss 客户端不能把明文 HTTP 101 当成握手成功 —— 那说明 TLS 根本没生效"
                        + "（SslHandler 缺失或插在了 HTTP 编解码器之后）");
            } catch (Exception expected) {
                assertTrue("失败原因必须是 TLS 层拒绝了这段明文（异常链里要有 SSLException）。"
                                + "若是 WebSocketHandshakeException，说明这段明文被 HTTP 编解码器"
                                + "处理了 —— TLS 被绕过。实际: " + describe(expected),
                        causeChainContainsSslException(expected));
            } finally {
                factory.close();
            }
            responder.join(10_000);
            if (serverFailure.get() != null) {
                throw new AssertionError("明文响应线程失败", serverFailure.get());
            }
        }
    }

    private static boolean causeChainContainsSslException(Throwable throwable) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (current instanceof javax.net.ssl.SSLException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    private static String describe(Throwable throwable) {
        StringBuilder text = new StringBuilder();
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            text.append(current.getClass().getName()).append(": ").append(current.getMessage()).append(" | ");
            if (current.getCause() == current) {
                break;
            }
        }
        return text.toString();
    }

    private static void readFully(InputStream in, byte[] target) throws IOException {
        int read = 0;
        while (read < target.length) {
            int count = in.read(target, read, target.length - read);
            if (count == -1) {
                throw new IOException("读满 " + target.length + " 字节之前连接已关闭（已读 " + read + "）");
            }
            read += count;
        }
    }
}
