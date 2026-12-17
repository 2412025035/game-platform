package com.zyd.game.gameserver.monitor;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * <b>只服务 {@code GET /metrics} 的 JDK HTTP 出口</b>。
 *
 * <p>与 {@code tools/sql-console} 同一个判断：端点只有一个，不值得为此引入 Web 框架。
 * 工作线程全部为 daemon，并在 {@link #close()} 时 {@code stop(0)}，因此指标出口不会
 * 阻止 JVM 退出，也不会让探针在关服后挂住。
 *
 * <h2>安全</h2>
 * 默认只绑定 {@code 127.0.0.1}；本服务没有鉴权，也不应承载除指标外的任何接口。
 * 需要跨机抓取时由部署显式改成内网地址，并用防火墙限定来源。<b>不要绑定公网网卡。</b>
 */
final class MetricsHttpServer {

    /** Prometheus 文本 exposition 0.0.4；Micrometer {@code scrape()} 默认输出该格式。 */
    static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private final HttpServer server;

    private final MetricsRuntime runtime;

    private MetricsHttpServer(HttpServer server, MetricsRuntime runtime) {
        this.server = server;
        this.runtime = runtime;
    }

    /**
     * 启动 HTTP 服务。
     *
     * @param config  端口与绑定地址；端口 0 由系统分配
     * @param runtime 提供抓取内容
     */
    static MetricsHttpServer start(MetricsConfig config, MetricsRuntime runtime) throws IOException {
        HttpServer server = HttpServer.create(
                new InetSocketAddress(config.bindAddress(), config.port()), 0);
        MetricsHttpServer metricsServer = new MetricsHttpServer(server, runtime);
        server.createContext("/metrics", metricsServer::handleMetrics);
        server.createContext("/", metricsServer::handleNotFound);
        server.setExecutor(Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "metrics-http");
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
        return metricsServer;
    }

    /** 实际监听端口（配置为 0 时用于测试）。 */
    int port() {
        return server.getAddress().getPort();
    }

    void close() {
        server.stop(0);
    }

    private void handleMetrics(HttpExchange exchange) throws IOException {
        try {
            if (!"/metrics".equals(exchange.getRequestURI().getPath())) {
                send(exchange, 404, "text/plain; charset=utf-8", "not found\n");
                return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                send(exchange, 405, "text/plain; charset=utf-8", "只支持 GET /metrics\n");
                return;
            }
            String body;
            try {
                body = runtime.scrape();
            } catch (RuntimeException e) {
                // 抓取失败返回 500，让 Prometheus 把 target 标成 down，而不是收到半份 200。
                send(exchange, 500, "text/plain; charset=utf-8",
                        "metrics scrape failed: " + e.getClass().getSimpleName() + "\n");
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", CONTENT_TYPE);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } finally {
            exchange.close();
        }
    }

    private void handleNotFound(HttpExchange exchange) throws IOException {
        try {
            send(exchange, 404, "text/plain; charset=utf-8", "not found\n");
        } finally {
            exchange.close();
        }
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
