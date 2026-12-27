package com.zyd.game.crossserver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * <b>只服务 {@code GET /metrics} 的 JDK HTTP 出口</b>（与 mainserver 的 {@code MetricsHttpServer} 同口径）。
 *
 * <p>端点只有一个，不值得引 Web 框架；工作线程全部为 daemon，{@link #close()} 时 {@code stop(0)}，
 * 不会阻止 JVM 退出。默认只绑 {@code 127.0.0.1}：指标没有鉴权，跨机抓取时显式改内网地址并由防火墙限定来源。
 */
final class CrossMetricsHttpServer implements AutoCloseable {

    /** Prometheus 文本 exposition 0.0.4；Micrometer {@code scrape()} 默认输出该格式。 */
    static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private final HttpServer server;

    /** HttpServer 工作执行器：每请求虚拟线程（处理器里的 scrape / 写响应不占用平台线程）。 */
    private final ExecutorService executor;

    private final PrometheusMeterRegistry registry;

    private CrossMetricsHttpServer(HttpServer server, ExecutorService executor, PrometheusMeterRegistry registry) {
        this.server = server;
        this.executor = executor;
        this.registry = registry;
    }

    static CrossMetricsHttpServer start(String bindAddress, int port, PrometheusMeterRegistry registry)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(bindAddress, port), 0);
        ExecutorService executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("crossserver-metrics-http-", 0).factory());
        CrossMetricsHttpServer metricsServer = new CrossMetricsHttpServer(server, executor, registry);
        server.createContext("/metrics", metricsServer::handleMetrics);
        server.createContext("/", metricsServer::handleNotFound);
        server.setExecutor(executor);
        server.start();
        return metricsServer;
    }

    /** 实际监听端口（配置为 0 时用于测试）。 */
    int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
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
                body = registry.scrape();
            } catch (RuntimeException e) {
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
