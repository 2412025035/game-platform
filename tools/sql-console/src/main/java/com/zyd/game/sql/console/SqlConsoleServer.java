package com.zyd.game.sql.console;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * <b>本地 HTTP 入口</b>：页面（{@code /console/}）与 API（{@code /api/...}）。
 *
 * <h2>为什么用 JDK 自带的 {@link HttpServer}</h2>
 * 只有十来个端点、单用户、无认证需求。引入 Spring Boot 换来的是「多一个模块 + 一套版本治理」，
 * 在这个规模上不划算 —— 与 {@code tools/config-export} 的 ConfigStudioMain 同一个判断。
 *
 * <h2>为什么只监听 127.0.0.1</h2>
 * 这里能对配置里的任意连接执行任意 SQL（含 {@code DROP}）。对外暴露等于把数据库交给任何
 * 能访问该端口的人。需要远程使用时走受控隧道并在前面加认证，不要改这里的绑定地址。
 *
 * <h2>失败语义</h2>
 * <ul>
 *   <li>参数/状态问题（连接不存在、结果过期、驱动缺失）：400 + {@code {"error":"..."}}，
 *       页面显示一行错误；</li>
 *   <li>SQL 本身的错误<b>不是</b> HTTP 错误：执行返回 200，错误落在报告的 {@code error} 字段里
 *       （页面要把「第几条、什么错」完整展示出来）；</li>
 *   <li>导出走分块传输：表头发出之后无法再改状态码，中途失败会在 CSV 末尾写一行
 *       {@code # 导出中断：...}（见 {@link #streamCsv}）；</li>
 *   <li>读写失败：500。</li>
 * </ul>
 *
 * <h2>并发</h2>
 * 固定 8 个处理线程；同一连接上的执行由 {@link SqlSessions} 串行。慢查询只会占住它自己的
 * 处理线程，不影响其它连接与静态资源。
 */
public final class SqlConsoleServer {

    private static final String RESOURCE_ROOT = "/console/";

    /** 导出文件名里的时间戳（导出发生的那一刻，不是原查询执行时刻）。 */
    private static final DateTimeFormatter EXPORT_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final SqlConsoleService service;
    private final Gson gson = new Gson();

    private SqlConsoleServer(SqlConsoleService service) {
        this.service = service;
    }

    /**
     * 起服务。
     *
     * @param port 端口；{@code 0} = 由系统分配（用例用）
     * @return 已启动的服务（调用方负责 {@code stop(0)}）
     */
    static HttpServer start(int port, SqlConsoleService service) throws IOException {
        SqlConsoleServer handler = new SqlConsoleServer(service);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", handler::handle);
        // 处理线程用 daemon：server.stop() 之后进程能干净退出（用例里尤其重要）。
        // HttpServer 自己的 dispatcher 线程不是 daemon，所以服务在跑时 JVM 不会退出。
        server.setExecutor(Executors.newFixedThreadPool(8, runnable -> {
            Thread thread = new Thread(runnable, "sql-console-http");
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
        return server;
    }

    // ------------------------------------------------------------------ 路由

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());

            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                sendResource(exchange, RESOURCE_ROOT + "index.html");
                return;
            }
            if ("GET".equals(method) && path.startsWith(RESOURCE_ROOT)) {
                sendResource(exchange, path);
                return;
            }
            if ("GET".equals(method) && "/api/profiles".equals(path)) {
                sendJson(exchange, 200, profilesJson());
                return;
            }
            if ("POST".equals(method) && "/api/profiles".equals(path)) {
                ConnectionProfile incoming = readProfile(exchange);
                ConnectionProfile saved = service.saveProfile(incoming);
                JsonObject root = new JsonObject();
                root.add("profile", profileJson(saved));
                sendJson(exchange, 200, gson.toJson(root));
                return;
            }
            if ("DELETE".equals(method) && "/api/profiles".equals(path)) {
                service.deleteProfile(required(query, "id"));
                sendJson(exchange, 200, profilesJson());
                return;
            }
            if ("POST".equals(method) && "/api/connect".equals(path)) {
                SqlSessions.ConnectInfo info = service.connect(required(query, "id"));
                JsonObject root = new JsonObject();
                root.addProperty("ok", true);
                root.addProperty("database", info.database());
                root.addProperty("server", info.server());
                sendJson(exchange, 200, gson.toJson(root));
                return;
            }
            if ("POST".equals(method) && "/api/disconnect".equals(path)) {
                service.disconnect(required(query, "id"));
                sendJson(exchange, 200, okJson());
                return;
            }
            if ("POST".equals(method) && "/api/execute".equals(path)) {
                String sql = readBody(exchange);
                ExecutionReport report = service.execute(required(query, "id"), sql);
                sendJson(exchange, 200, reportJson(report));
                return;
            }
            if ("GET".equals(method) && "/api/history".equals(path)) {
                sendJson(exchange, 200, historyJson(service.history()));
                return;
            }
            if ("DELETE".equals(method) && "/api/history".equals(path)) {
                service.clearHistory();
                sendJson(exchange, 200, okJson());
                return;
            }
            if ("GET".equals(method) && "/api/export".equals(path)) {
                streamCsv(exchange, required(query, "resultId"), parseInt(query.get("index"), "index"));
                return;
            }
            if ("GET".equals(method) && "/api/ddl/scopes".equals(path)) {
                sendJson(exchange, 200, ddlScopesJson(service.ddlScopes()));
                return;
            }
            if ("POST".equals(method) && "/api/ddl/plan".equals(path)) {
                DdlService.PlanView plan = service.ddlPlan(required(query, "id"),
                        required(query, "scope"), query.getOrDefault("appScopes", ""));
                sendJson(exchange, 200, ddlPlanJson(plan));
                return;
            }
            if ("POST".equals(method) && "/api/ddl/run".equals(path)) {
                String sql = readBody(exchange);
                DdlService.RunView run = service.ddlRun(required(query, "id"),
                        required(query, "scope"), query.getOrDefault("appScopes", ""), sql);
                sendJson(exchange, 200, ddlRunJson(run));
                return;
            }
            sendJson(exchange, 404, errorJson("没有这个接口：" + method + " " + path));
        } catch (IllegalArgumentException | IllegalStateException e) {
            sendJson(exchange, 400, errorJson(e.getMessage()));
        } catch (UncheckedIOException e) {
            // 状态文件写不进去（磁盘满 / 只读 / 权限）—— 这是环境问题，不是参数问题。
            sendJson(exchange, 500, errorJson("读写失败：" + e.getMessage()));
        } catch (IOException e) {
            sendJson(exchange, 500, errorJson("读写失败：" + e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ 请求解析

    private static ConnectionProfile readProfile(HttpExchange exchange) throws IOException {
        String body = readBody(exchange);
        try {
            ConnectionProfile profile = new Gson().fromJson(body, ConnectionProfile.class);
            if (profile == null) {
                throw new IllegalArgumentException("连接配置为空");
            }
            return profile;
        } catch (JsonSyntaxException e) {
            throw new IllegalArgumentException("连接配置不是合法 JSON：" + e.getMessage());
        }
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static String required(Map<String, String> query, String key) {
        String value = query.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少参数：" + key);
        }
        return value;
    }

    private static int parseInt(String value, String key) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少参数：" + key);
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("参数 " + key + " 不是整数：" + value);
        }
    }

    private static Map<String, String> query(String rawQuery) {
        Map<String, String> values = new LinkedHashMap<String, String>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return values;
        }
        for (String pair : rawQuery.split("&")) {
            int at = pair.indexOf('=');
            if (at <= 0) {
                continue;
            }
            values.put(URLDecoder.decode(pair.substring(0, at), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(at + 1), StandardCharsets.UTF_8));
        }
        return values;
    }

    // ------------------------------------------------------------------ JSON 形状

    private String profilesJson() {
        JsonObject root = new JsonObject();
        root.addProperty("maxRows", service.maxRows());
        JsonArray array = new JsonArray();
        for (ConnectionProfile profile : service.profiles()) {
            JsonObject item = profileJson(profile);
            item.addProperty("connected", service.isConnected(profile.getId()));
            item.addProperty("database", service.currentDatabase(profile.getId()));
            array.add(item);
        }
        root.add("profiles", array);
        return gson.toJson(root);
    }

    /** 注意：<b>永远不输出口令</b>。页面编辑时口令留空表示「保持不变」。 */
    private static JsonObject profileJson(ConnectionProfile profile) {
        JsonObject item = new JsonObject();
        item.addProperty("id", profile.getId());
        item.addProperty("name", profile.getName());
        item.addProperty("url", profile.getUrl());
        item.addProperty("user", profile.getUser());
        item.addProperty("driverClass", profile.getDriverClass());
        item.addProperty("rememberPassword", profile.isRememberPassword());
        return item;
    }

    private static String reportJson(ExecutionReport report) {
        JsonObject root = new JsonObject();
        root.addProperty("resultId", report.resultId());
        root.addProperty("profileId", report.profileId());
        root.addProperty("profileName", report.profileName());
        root.addProperty("database", report.database());
        root.addProperty("at", report.at());
        root.addProperty("elapsedMs", report.elapsedMs());
        root.addProperty("ok", report.ok());
        root.addProperty("failedIndex", report.failedIndex());
        root.addProperty("error", report.error());
        JsonArray statements = new JsonArray();
        for (StatementResult statement : report.statements()) {
            statements.add(statementJson(statement));
        }
        root.add("statements", statements);
        return new Gson().toJson(root);
    }

    private static JsonObject statementJson(StatementResult statement) {
        JsonObject item = new JsonObject();
        item.addProperty("index", statement.index());
        item.addProperty("sql", statement.sql());
        item.addProperty("elapsedMs", statement.elapsedMs());
        item.addProperty("updateCount", statement.updateCount());
        item.addProperty("truncated", statement.truncated());
        item.addProperty("error", statement.error());
        if (statement.columns() != null) {
            JsonArray columns = new JsonArray();
            for (String column : statement.columns()) {
                columns.add(column);
            }
            item.add("columns", columns);
            JsonArray rows = new JsonArray();
            for (List<String> row : statement.rows()) {
                JsonArray cells = new JsonArray();
                for (String cell : row) {
                    cells.add(cell);
                }
                rows.add(cells);
            }
            item.add("rows", rows);
        }
        return item;
    }

    private static String historyJson(List<HistoryEntry> entries) {
        JsonObject root = new JsonObject();
        JsonArray array = new JsonArray();
        for (HistoryEntry entry : entries) {
            JsonObject item = new JsonObject();
            item.addProperty("at", entry.getAt());
            item.addProperty("profileName", entry.getProfileName());
            item.addProperty("database", entry.getDatabase());
            item.addProperty("sql", entry.getSql());
            item.addProperty("elapsedMs", entry.getElapsedMs());
            item.addProperty("ok", entry.isOk());
            item.addProperty("summary", entry.getSummary());
            item.addProperty("error", entry.getError());
            array.add(item);
        }
        root.add("entries", array);
        return new Gson().toJson(root);
    }

    private static String okJson() {
        JsonObject root = new JsonObject();
        root.addProperty("ok", true);
        return new Gson().toJson(root);
    }

    // ------------------------------------------------------------------ 批量 DDL 的 JSON

    private static String ddlScopesJson(List<DdlService.ScopeInfo> scopes) {
        JsonObject root = new JsonObject();
        JsonArray array = new JsonArray();
        for (DdlService.ScopeInfo scope : scopes) {
            JsonObject item = new JsonObject();
            item.addProperty("value", scope.value());
            item.addProperty("sharded", scope.sharded());
            item.add("databases", stringsJson(scope.databases()));
            array.add(item);
        }
        root.add("scopes", array);
        return new Gson().toJson(root);
    }

    private static String ddlPlanJson(DdlService.PlanView plan) {
        JsonObject root = new JsonObject();
        root.addProperty("scope", plan.scope());
        root.addProperty("sharded", plan.sharded());
        root.addProperty("databases", plan.databases());
        root.add("targets", targetsJson(plan.targets()));
        root.add("lines", stringsJson(plan.lines()));
        return new Gson().toJson(root);
    }

    private static String ddlRunJson(DdlService.RunView run) {
        JsonObject root = new JsonObject();
        root.addProperty("ok", run.ok());
        root.addProperty("summary", run.summary());
        root.addProperty("error", run.error());
        root.addProperty("elapsedMs", run.elapsedMs());
        root.add("succeeded", targetsJson(run.succeeded()));
        root.add("remaining", targetsJson(run.remaining()));
        root.add("failedTarget", run.failedTarget() == null
                ? JsonNull.INSTANCE : targetJson(run.failedTarget()));
        root.add("lines", stringsJson(run.lines()));
        return new Gson().toJson(root);
    }

    private static JsonArray targetsJson(List<DdlService.Target> targets) {
        JsonArray array = new JsonArray();
        for (DdlService.Target target : targets) {
            array.add(targetJson(target));
        }
        return array;
    }

    private static JsonObject targetJson(DdlService.Target target) {
        JsonObject item = new JsonObject();
        item.addProperty("instance", target.instance());
        item.addProperty("database", target.database());
        return item;
    }

    private static JsonArray stringsJson(List<String> values) {
        JsonArray array = new JsonArray();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    private static String errorJson(String message) {
        JsonObject root = new JsonObject();
        root.addProperty("error", message == null ? "未知错误" : message);
        return new Gson().toJson(root);
    }

    // ------------------------------------------------------------------ 响应

    private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 流式导出：重新执行那条查询，边读边写 CSV。
     *
     * <p>响应长度未知，用分块传输（{@code sendResponseHeaders(200, 0)}）。因此
     * <b>表头一旦发出，中途失败就改不了状态码</b>：此时在末尾写一行
     * {@code # 导出中断：...}，宁可让文件里多一行标记，也不要让用户以为导出完整。
     * 在发出表头之前失败（连不上、不是查询、SQL 错）仍然返回 400 + JSON。
     */
    private void streamCsv(HttpExchange exchange, String resultId, int index) throws IOException {
        OutputStream out = exchange.getResponseBody();
        AtomicBoolean begun = new AtomicBoolean();
        try {
            service.exportTo(resultId, index, chunk -> {
                if (begun.compareAndSet(false, true)) {
                    exchange.getResponseHeaders().set("Content-Type", "text/csv; charset=utf-8");
                    // 文件名是 ASCII（sql-<时间戳>-<序号>.csv），不需要 RFC 5987 编码。
                    exchange.getResponseHeaders().set("Content-Disposition",
                            "attachment; filename=\"sql-" + EXPORT_TIME.format(LocalDateTime.now())
                                    + "-" + (index + 1) + ".csv\"");
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    // 0 = 长度未知，分块传输。
                    exchange.sendResponseHeaders(200, 0);
                }
                out.write(chunk.getBytes(StandardCharsets.UTF_8));
            });
        } catch (IllegalArgumentException | IllegalStateException e) {
            if (begun.get()) {
                writeQuietly(out, "\r\n# 导出中断：" + e.getMessage() + "\r\n");
            } else {
                sendJson(exchange, 400, errorJson(e.getMessage()));
            }
        } catch (IOException e) {
            if (!begun.get()) {
                sendJson(exchange, 500, errorJson("读写失败：" + e.getMessage()));
            }
            // 已发头：客户端断开或写失败，无处可报，直接结束
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
                // 连接已断
            }
        }
    }

    private static void writeQuietly(OutputStream out, String text) {
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // 客户端已断开
        }
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] bytes)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /**
     * 静态资源：从 classpath 的 {@code /console/} 下按路径直取（打 jar 之后 classpath 不能列目录，
     * 只能按精确路径取）。
     *
     * <p>两道拒绝：{@code ..} 与反斜杠（Windows 上会绕过前缀判断）；扩展名白名单
     * （这个服务能对数据库执行任意 SQL 已经是必要的，但没必要再多一个「读任意文件」的口子）。
     */
    private void sendResource(HttpExchange exchange, String path) throws IOException {
        String name = path.substring(RESOURCE_ROOT.length());
        if (name.isEmpty()) {
            name = "index.html";
        }
        if (name.contains("..") || name.contains("\\") || name.contains("//")) {
            sendJson(exchange, 404, errorJson("非法资源路径"));
            return;
        }
        String contentType = contentTypeOf(name);
        if (contentType == null) {
            sendJson(exchange, 404, errorJson("没有这个资源：" + name));
            return;
        }
        try (InputStream in = SqlConsoleServer.class.getResourceAsStream(RESOURCE_ROOT + name)) {
            if (in == null) {
                sendJson(exchange, 404, errorJson("资源缺失：" + RESOURCE_ROOT + name));
                return;
            }
            byte[] bytes = in.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", contentType);
            // 资源名固定、没有内容哈希：一律 no-store。长期缓存会让「改了页面重新构建」
            // 在浏览器里静默不生效（查起来最费劲的一类问题）。
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private static String contentTypeOf(String name) {
        if (name.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (name.endsWith(".js") || name.endsWith(".mjs")) {
            return "text/javascript; charset=utf-8";
        }
        if (name.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (name.endsWith(".json")) {
            return "application/json; charset=utf-8";
        }
        if (name.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (name.endsWith(".ico")) {
            return "image/x-icon";
        }
        return null;
    }
}
