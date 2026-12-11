package com.zyd.game.tools.protogen;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.awt.Desktop;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 协议产物生成器的<b>本地可视化界面</b>：本机回环地址起一个页面，点按钮就能扫描 / 校验 / 生成。
 *
 * <h2>它不改变运行模式</h2>
 * 网页与命令行走的是同一份 {@link ProtoGenPipeline}：同一组参数、同一套校验规则、同一个退出码。
 * 网页只是把「跑一次 + 看日志」变成按钮，因此不存在「界面上说一致、命令行说不一致」的可能。
 * 命令行入口 {@link ProtoGenMain} 的行为保持原样（参数、输出、退出码都不变）。
 *
 * <h2>安全边界</h2>
 * 只绑定 {@link InetAddress#getLoopbackAddress()}（127.0.0.1 / ::1），不做认证：
 * 这是开发机 / 构建机上的本地工具，和 {@code tools/sql-console} 同一个判断。
 * 「生成」会写仓库里的文件，所以页面在执行前要求确认一次。
 *
 * <h2>并发</h2>
 * 同一时刻只允许一次运行：两次生成同时写同一批产物会得到半新半旧的文件。
 * 用 {@link ReentrantLock#tryLock()} 拒绝并发请求（返回 409），而不是排队 ——
 * 排队会让使用者以为「点了没反应」，而 409 能明确告诉他正在跑。
 */
public final class ProtoGenWebMain {

    /** 默认端口：与 sql-console 的 8766 错开，避免同时打开两个工具时抢端口。 */
    private static final int DEFAULT_PORT = 8767;

    private ProtoGenWebMain() {
    }

    public static void main(String[] args) {
        int exitCode;
        try {
            exitCode = run(args);
        } catch (Throwable t) {
            System.err.println("proto-gen-web 启动失败: " + t);
            t.printStackTrace(System.err);
            exitCode = 2;
        }
        System.exit(exitCode);
    }

    static int run(String[] args) throws IOException {
        Map<String, String> options = new java.util.LinkedHashMap<>();
        boolean noBrowser = false;
        for (String arg : args) {
            if ("--help".equals(arg) || "-h".equals(arg)) {
                printUsage();
                return 0;
            }
            if ("--no-browser".equals(arg)) {
                noBrowser = true;
                continue;
            }
            if (!arg.startsWith("--") || !arg.contains("=")) {
                System.err.println("[proto-gen-web] 无法识别的参数: " + arg);
                printUsage();
                return 1;
            }
            int eq = arg.indexOf('=');
            options.put(arg.substring(2, eq), arg.substring(eq + 1));
        }

        List<ProtoProblem> problems = new ArrayList<>();
        Path platformRoot = ProtoGenPipeline.resolvePlatformRoot(options.get("platform-root"),
                options.get("proto-root"), problems);
        if (!problems.isEmpty()) {
            return fail(problems);
        }
        Path protoRoot = options.containsKey("proto-root")
                ? Path.of(options.get("proto-root")).toAbsolutePath().normalize()
                : platformRoot.resolve("proto");
        if (!Files.isDirectory(protoRoot)) {
            problems.add(new ProtoProblem("--proto-root", "协议目录不存在: " + protoRoot));
            return fail(problems);
        }
        Path protoc = ProtocRunner.resolve(options.get("protoc"), problems);
        if (!problems.isEmpty()) {
            return fail(problems);
        }
        int port = DEFAULT_PORT;
        if (options.containsKey("port")) {
            try {
                port = Integer.parseInt(options.get("port"));
            } catch (NumberFormatException e) {
                problems.add(new ProtoProblem("--port", "端口必须是数字: " + options.get("port")));
                return fail(problems);
            }
        }

        ProtoGenWebMain server = new ProtoGenWebMain();
        server.start(platformRoot, protoRoot, protoc, port);
        String url = "http://127.0.0.1:" + port + "/";
        System.out.println("[proto-gen-web] platform-root=" + platformRoot);
        System.out.println("[proto-gen-web] proto-root=" + protoRoot);
        System.out.println("[proto-gen-web] protoc=" + protoc);
        System.out.println("[proto-gen-web] 已启动：" + url + "（Ctrl+C 停止）");
        if (!noBrowser) {
            openBrowser(url);
        }
        // 进程靠 Ctrl+C 结束；HttpServer 自己的 dispatcher 是守护线程，主线程在此等待。
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 0;
    }

    private final ReentrantLock runLock = new ReentrantLock();

    private Path platformRoot;

    private Path protoRoot;

    private Path protoc;

    private HttpServer httpServer;

    private void start(Path platformRoot, Path protoRoot, Path protoc, int port) throws IOException {
        this.platformRoot = platformRoot;
        this.protoRoot = protoRoot;
        this.protoc = protoc;

        httpServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        httpServer.createContext("/", new StaticHandler());
        httpServer.createContext("/api/state", new StateHandler());
        httpServer.createContext("/api/inspect", new RunHandler(ProtoGenPipeline.Mode.INSPECT));
        httpServer.createContext("/api/check", new RunHandler(ProtoGenPipeline.Mode.CHECK));
        httpServer.createContext("/api/generate", new RunHandler(ProtoGenPipeline.Mode.GENERATE));
        httpServer.setExecutor(Executors.newFixedThreadPool(2));
        httpServer.start();
    }

    /** 首页：从 classpath 读取，打进 jar 后发行包里也能直接用。 */
    private static final class StaticHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            if (!"/".equals(path) && !"/index.html".equals(path)) {
                send(exchange, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
                return;
            }
            try (InputStream in = ProtoGenWebMain.class.getResourceAsStream("/proto-gen/index.html")) {
                if (in == null) {
                    send(exchange, 500, "text/plain; charset=utf-8",
                            "缺少资源 /proto-gen/index.html（打包时漏了 src/main/resources？）"
                                    .getBytes(StandardCharsets.UTF_8));
                    return;
                }
                send(exchange, 200, "text/html; charset=utf-8", in.readAllBytes());
            }
        }
    }

    /** 当前配置：页面顶部显示，免得使用者不知道这次是在哪个目录上跑。 */
    private final class StateHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            StringBuilder sb = new StringBuilder(256);
            sb.append('{');
            sb.append("\"platformRoot\":").append(json(platformRoot.toString())).append(',');
            sb.append("\"protoRoot\":").append(json(protoRoot.toString())).append(',');
            sb.append("\"protoc\":").append(json(protoc.toString())).append(',');
            sb.append("\"javaVersion\":").append(json(System.getProperty("java.version")));
            sb.append('}');
            sendJson(exchange, 200, sb.toString());
        }
    }

    /** 扫描 / 校验 / 生成：三种模式共用同一个管线，只在结果里回报实际模式。 */
    private final class RunHandler implements HttpHandler {

        private final ProtoGenPipeline.Mode mode;

        private RunHandler(ProtoGenPipeline.Mode mode) {
            this.mode = mode;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"exitCode\":1,\"log\":[\"只接受 POST：页面按钮会自己发 POST。\"],\"specs\":[]}");
                return;
            }
            if (!runLock.tryLock()) {
                sendJson(exchange, 409,
                        "{\"exitCode\":1,\"log\":[\"上一次运行还没结束，请等它完成（并发写同一批产物会得到半新半旧的文件）。\"],\"specs\":[]}");
                return;
            }
            try {
                ProtoGenPipeline.Result result = ProtoGenPipeline.run(
                        new ProtoGenPipeline.Options(platformRoot, protoRoot, protoc, mode));
                sendJson(exchange, 200, toJson(result, mode));
            } catch (Throwable t) {
                sendJson(exchange, 500, "{\"exitCode\":2,\"log\":[" + json("运行失败: " + t) + "],\"specs\":[]}");
            } finally {
                runLock.unlock();
            }
        }
    }

    private String toJson(ProtoGenPipeline.Result result, ProtoGenPipeline.Mode mode) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append('{');
        sb.append("\"mode\":").append(json(mode.name().toLowerCase())).append(',');
        sb.append("\"exitCode\":").append(result.exitCode).append(',');
        sb.append("\"log\":[");
        for (int i = 0; i < result.log.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(json(result.log.get(i)));
        }
        sb.append("],\"specs\":[");
        for (int i = 0; i < result.specs.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ProtoSpec spec = result.specs.get(i);
            sb.append('{');
            sb.append("\"file\":").append(json(displayPath(spec.protoFile))).append(',');
            sb.append("\"package\":").append(json(spec.packageName)).append(',');
            sb.append("\"syntax\":").append(json(spec.syntax.isEmpty() ? "proto2" : spec.syntax)).append(',');
            sb.append("\"hasService\":").append(spec.hasService).append(',');
            sb.append("\"entries\":[");
            for (int j = 0; j < spec.entries.size(); j++) {
                if (j > 0) {
                    sb.append(',');
                }
                ProtoSpec.Entry entry = spec.entries.get(j);
                sb.append('{');
                sb.append("\"kind\":").append(json(kindName(entry.kind))).append(',');
                sb.append("\"cmd\":").append(json(entry.cmd)).append(',');
                sb.append("\"message\":").append(json(entry.message)).append(',');
                sb.append("\"desc\":").append(json(entry.desc));
                sb.append('}');
            }
            sb.append("]}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private String displayPath(Path file) {
        Path absolute = file.toAbsolutePath().normalize();
        Path root = protoRoot.toAbsolutePath().normalize();
        return absolute.startsWith(root) ? root.relativize(absolute).toString().replace('\\', '/') : absolute.toString();
    }

    private static String kindName(ProtoSpec.Kind kind) {
        switch (kind) {
            case REQUEST:
                return "req";
            case REQUEST_ONEWAY:
                return "req-oneway";
            case RESPONSE:
                return "resp";
            case PUSH:
                return "push";
            default:
                return kind.name().toLowerCase();
        }
    }

    private static void openBrowser(String url) {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url));
            }
        } catch (Throwable t) {
            // 打开浏览器失败不影响服务本身：地址已经打印在控制台上。
            System.out.println("[proto-gen-web] 自动打开浏览器失败（" + t + "），请手动访问上面的地址");
        }
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static String json(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(value.length() + 8);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static int fail(List<ProtoProblem> problems) {
        for (ProtoProblem problem : problems) {
            System.err.println("[proto-gen-web] " + problem);
        }
        return 1;
    }

    private static void printUsage() {
        System.out.println("用法: ProtoGenWebMain [选项]");
        System.out.println("  --port=<端口>          监听端口，默认 " + DEFAULT_PORT + "（只绑 127.0.0.1）");
        System.out.println("  --platform-root=<目录>  game-platform 根（含 pom.xml 与 proto/）；不传则从工作目录向上探测");
        System.out.println("  --proto-root=<目录>     协议目录；不传则用 <platform-root>/proto");
        System.out.println("  --protoc=<可执行文件>   protoc 路径；不传则依次查环境变量 PROTOC、D:/protoc/bin、PATH");
        System.out.println("  --no-browser            不自动打开浏览器");
        System.out.println("  --help                  打印本说明");
        System.out.println();
        System.out.println("页面提供三种操作：重新扫描（只解析）、校验（等同于命令行 --check）、生成（写盘）。");
    }
}
