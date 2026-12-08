package com.zyd.game.config.export;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zyd.game.config.runtime.ConfigManifest;
import com.zyd.game.config.runtime.ConfigTableException;
import com.zyd.game.config.runtime.SnapshotPublisher;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>config-studio 的本地 Web 入口</b>：起一个只监听回环的小服务，浏览器里选工作簿 → 校验 → 导出。
 *
 * <h2>为什么用 JDK 自带的 {@link HttpServer} 而不是 Spring Boot</h2>
 * 这里只有三个端点、单用户、无认证需求，{@code HttpServer} 够用且<b>不新增依赖</b>：
 * Boot 的价值（静态资源、JSON 绑定、fat jar）在这个规模上换来的是「多一个模块 + 一套版本治理」，
 * 而 {@code gm} 已经为那套治理付过一次代价（见 {@code gm/pom.xml} 的注释）。
 * 方案选择本身（本地 Web vs 桌面 vs Excel 插件）见 {@code docs/config-strategy.md} §11。
 *
 * <h2>为什么只监听 127.0.0.1</h2>
 * 它能读本机任意路径的 xlsx 并写产物目录 —— 对外暴露等于把「任意文件读 + 写」挂到网上。
 * 需要远程使用时放进受控隧道，不要改这里的绑定地址。
 *
 * <h2>端点</h2>
 * <ul>
 *   <li>{@code GET /} —— 页面（{@code studio/index.html}）；</li>
 *   <li>{@code GET /api/roots} —— 目录记忆（最近用过的在前）+ 上次用的那个；</li>
 *   <li>{@code POST /api/roots?path=<目录>} —— 记住一个目录（移到最前，最多 10 个）；</li>
 *   <li>{@code DELETE /api/roots?path=<目录>} —— 忘掉一个目录；</li>
 *   <li>{@code GET /api/scan?root=<描述符目录>} —— 列出工作簿；</li>
 *   <li>{@code POST /api/check} —— 校验，请求体是描述符路径（一行一个）；</li>
 *   <li>{@code POST /api/export?root=<描述符根>} —— 校验并导出到该根推导出的 {@code common_conf}，请求体同上。</li>
 * </ul>
 * 请求体用纯文本（一行一个路径）而不是 JSON：HTTP 面只有几种形状，手写解析器比引一个 JSON 绑定更省。
 * （目录记忆的文件读写用了 gson —— 那是模块已有依赖，见 {@link RootsStore}。）
 *
 * <h2>失败语义</h2>
 * <b>校验不通过</b>是正常结果：HTTP 200 + {@code ok:false} + 问题清单（页面要展示它）。
 * 只有「路径不对 / 读写失败」才是 4xx/5xx —— 那时页面显示一行错误，不要让人以为是配置问题。
 *
 * <p><b>并发</b>：每个请求独立处理；导出串行化（单用户工具，不值得加锁，但同一目录并发导出
 * 会互相覆盖产物 —— 页面按钮在请求返回前禁用）。
 */
public final class ConfigStudioMain {

    /** 默认端口：与 gm（17000）错开，避免两个本地工具抢端口。 */
    private static final int DEFAULT_PORT = 8765;

    /** 发布目录的环境变量名（与 {@code --publish-dir=} 等价）。 */
    static final String PUBLISH_DIR_ENV = "CONFIG_STUDIO_PUBLISH_DIR";

    private ConfigStudioMain() {
    }

    public static void main(String[] args) {
        // 必须在任何 POI 类加载之前：否则 log4j 会往 stderr 打一行「找不到实现」，
        // 被使用者当成工具报错。理由与实测见 ConfigExportMain 的同名设置。
        System.setProperty("log4j2.loggerContextFactory",
                "org.apache.logging.log4j.simple.SimpleLoggerContextFactory");

        Map<String, String> options = parse(args);
        int port = intOption(options, "port", DEFAULT_PORT);
        Path defaultRoot = options.containsKey("root") ? Path.of(options.get("root"))
                : Path.of("config");

        // 目录记忆：默认落在用户目录，--state 可以改到别处（用例必须显式给，否则会写用户目录）。
        Path stateFile = options.containsKey("state") ? Path.of(options.get("state"))
                : RootsStore.defaultFile();
        RootsStore roots = new RootsStore(stateFile);
        if (java.nio.file.Files.isDirectory(defaultRoot)) {
            try {
                roots.remember(defaultRoot);
            } catch (IOException e) {
                System.err.println("记不住描述符目录（" + defaultRoot + "）：" + e.getMessage());
            }
        }

        StudioBackend service = StudioBackends.forRoot(defaultRoot);
        // 开发环境发布目录：--publish-dir 优先，其次环境变量。都没有时「发布」按钮会明确报错，
        // 而不是把产物悄悄写到某个默认位置（那样没人知道线上跑的是哪一份）。
        Path publishDir = publishDir(options);
        HttpServer server;
        try {
            server = start(port, service, defaultRoot, roots, publishDir);
        } catch (IOException e) {
            System.err.println("起不了本地服务（端口 " + port + " 被占用？）：" + e.getMessage()
                    + "；用 --port=<其它端口> 换一个");
            return;
        }

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        System.out.println("config-studio 已启动：" + url);
        System.out.println("描述符目录默认：" + defaultRoot.toAbsolutePath().normalize());
        System.out.println("产物目录（自动推导）："
                + derivedOut(defaultRoot).toAbsolutePath().normalize());
        System.out.println("开发环境发布目录：" + (publishDir == null ? "（未配置：--publish-dir 或 "
                + PUBLISH_DIR_ENV + "）" : publishDir));
        System.out.println("目录记忆：" + stateFile.toAbsolutePath().normalize()
                + "（页面下拉框里的「最近用过的目录」）");
        System.out.println("关闭：Ctrl+C");
        if (!options.containsKey("no-browser")) {
            openBrowser(url);
        }
    }

    /**
     * 开发环境发布目录：{@code --publish-dir} 优先，其次环境变量 {@link #PUBLISH_DIR_ENV}。
     *
     * @return 绝对路径；没配置返回 {@code null}（此时「发布」会明确报错，不会静默写到某处）
     */
    static Path publishDir(Map<String, String> options) {
        String fromArgs = options.get("publish-dir");
        String value = fromArgs != null && !fromArgs.isBlank()
                ? fromArgs.trim() : System.getenv(PUBLISH_DIR_ENV);
        if (value == null || value.isBlank()) {
            return null;
        }
        return Path.of(value.trim()).toAbsolutePath().normalize();
    }

    /** 尽力打开浏览器；失败只提示，不影响服务（无头环境、容器里很常见）。 */
    private static void openBrowser(String url) {
        try {
            if (java.awt.Desktop.isDesktopSupported()) {
                java.awt.Desktop.getDesktop().browse(URI.create(url));
                return;
            }
        } catch (Exception ignored) {
            // 落到下面的提示
        }
        System.out.println("（没能自动打开浏览器，请手动访问上面的地址）");
    }

    // ------------------------------------------------------------------ 路由

    /**
     * 起一个本地服务（用例也用它，所以给包内可见的注入点）。
     *
     * @param port        端口；{@code 0} = 由系统分配（用例用）
     * @param service     业务层
     * @param defaultRoot 页面默认的描述符目录（产物目录由它推导，见 {@link #derivedOut}）
     * @param roots       目录记忆；<b>用例必须传临时文件</b>，否则会写进用户目录
     * @return 已启动的服务（调用方负责 {@code stop(0)}）
     */
    static HttpServer start(int port, StudioBackend service, Path defaultRoot, RootsStore roots)
            throws IOException {
        return start(port, service, defaultRoot, roots, null);
    }

    /**
     * 起一个本地服务（用例也用它，所以给包内可见的注入点）。
     *
     * @param port        端口；{@code 0} = 由系统分配（用例用）
     * @param service     业务层
     * @param defaultRoot 页面默认的描述符目录（产物目录由它推导，见 {@link #derivedOut}）
     * @param roots       目录记忆；<b>用例必须传临时文件</b>，否则会写进用户目录
     * @param publishDir  开发环境发布目录；{@code null} = 没配置（发布接口会报错）
     * @return 已启动的服务（调用方负责 {@code stop(0)}）
     */
    static HttpServer start(int port, StudioBackend service, Path defaultRoot, RootsStore roots,
                            Path publishDir)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", exchange -> handle(exchange, service, defaultRoot, roots, publishDir));
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
        server.start();
        return server;
    }

    private static void handle(HttpExchange exchange, StudioBackend service, Path defaultRoot,
                               RootsStore roots, Path publishDir)
            throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            if ("GET".equals(exchange.getRequestMethod()) && "/api/roots".equals(path)) {
                send(exchange, 200, "application/json; charset=utf-8", rootsJson(roots, defaultRoot));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && "/api/roots".equals(path)) {
                roots.remember(requiredPath(query, "path"));
                send(exchange, 200, "application/json; charset=utf-8", rootsJson(roots, defaultRoot));
                return;
            }
            if ("DELETE".equals(exchange.getRequestMethod()) && "/api/roots".equals(path)) {
                roots.forget(requiredPath(query, "path"));
                send(exchange, 200, "application/json; charset=utf-8", rootsJson(roots, defaultRoot));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && ("/".equals(path) || "/index.html".equals(path))) {
                sendResource(exchange, "/studio/index.html");
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && "/api/scan".equals(path)) {
                Path root = query.containsKey("root") ? Path.of(query.get("root")) : defaultRoot;
                List<StudioReport.WorkbookItem> items = service.scan(root);
                send(exchange, 200, "application/json; charset=utf-8", scanJson(root, items));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && "/api/browse".equals(path)) {
                Path dir = query.containsKey("path") ? Path.of(query.get("path")) : defaultRoot;
                send(exchange, 200, "application/json; charset=utf-8", browseJson(dir));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && path.startsWith("/studio/")) {
                sendResource(exchange, path);
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && "/api/check".equals(path)) {
                List<Path> descriptors = readDescriptors(exchange);
                send(exchange, 200, "application/json; charset=utf-8",
                        checkJson(service.check(descriptors)));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && "/api/export".equals(path)) {
                List<Path> descriptors = readDescriptors(exchange);
                // 产物目录不让人填：它由描述符根按规则推导（同级 common_conf），见 derivedOut。
                Path root = query.containsKey("root") ? Path.of(query.get("root")) : defaultRoot;
                Path outDir = derivedOut(root);
                send(exchange, 200, "application/json; charset=utf-8",
                        exportJson(service.export(descriptors, outDir), outDir));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && "/api/publish".equals(path)) {
                List<Path> descriptors = readDescriptors(exchange);
                Path root = query.containsKey("root") ? Path.of(query.get("root")) : defaultRoot;
                Path outDir = derivedOut(root);
                Path target = query.containsKey("target")
                        ? Path.of(query.get("target")).toAbsolutePath().normalize() : publishDir;
                if (target == null) {
                    throw new IllegalArgumentException("没有配置开发环境发布目录：启动时加 "
                            + "--publish-dir=<目录>，或设环境变量 " + PUBLISH_DIR_ENV
                            + "（也可在请求里用 ?target=）");
                }
                // 先导出（含校验），再整体发布：导出失败不会动到发布目录。
                service.export(descriptors, outDir);
                SnapshotPublisher.publish(outDir, target);
                send(exchange, 200, "application/json; charset=utf-8", publishJson(outDir, target));
                return;
            }
            send(exchange, 404, "application/json; charset=utf-8", "{\"error\":\"没有这个接口\"}");
        } catch (IllegalArgumentException | IllegalStateException | ConfigTableException e) {
            // 参数/状态问题：页面显示一行错误即可，不要让它看起来像配置有错。
            send(exchange, 400, "application/json; charset=utf-8", errorJson(e.getMessage()));
        } catch (IOException e) {
            send(exchange, 500, "application/json; charset=utf-8",
                    errorJson("读写失败：" + e.getMessage()));
        }
    }

    private static List<Path> readDescriptors(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        List<Path> descriptors = new ArrayList<>();
        for (String line : body.split("\\R")) {
            String text = line.trim();
            if (!text.isEmpty()) {
                descriptors.add(Path.of(text));
            }
        }
        if (descriptors.isEmpty()) {
            throw new IllegalArgumentException("没有选中任何工作簿（请求体里没有描述符路径）");
        }
        return descriptors;
    }

    /** 目录记忆的 HTTP 形状：{@code {"current": "...", "roots": ["最近", "更早", ...]}}。 */
    private static String rootsJson(RootsStore roots, Path defaultRoot) {
        List<String> saved = roots.roots();
        String current = roots.first();
        if (current == null) {
            // 没有记忆时退回启动参数给的那个；它不存在就留空，让页面提示「先选目录」，
            // 而不是先报一句「目录不存在」让人以为工具坏了。
            Path normalized = defaultRoot.toAbsolutePath().normalize();
            current = java.nio.file.Files.isDirectory(normalized) ? normalized.toString() : "";
        }
        StringBuilder json = new StringBuilder();
        json.append("{\"current\":").append(quote(current)).append(",\"roots\":[");
        for (int i = 0; i < saved.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append(quote(saved.get(i)));
        }
        return json.append("]}").toString();
    }

    /** 必填的路径参数；缺了就是 400（页面会显示一行错误，而不是静默用默认值）。 */
    private static Path requiredPath(Map<String, String> query, String key) {
        String text = query.get(key);
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("缺少参数：" + key);
        }
        return Path.of(text);
    }

    private static Map<String, String> query(String rawQuery) {
        Map<String, String> values = new LinkedHashMap<>();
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

    private static void send(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    // ------------------------------------------------------------------ JSON（手写：只有几种形状）

    private static String scanJson(Path root, List<StudioReport.WorkbookItem> items) {
        StringBuilder json = new StringBuilder();
        json.append("{\"root\":").append(quote(root.toAbsolutePath().normalize().toString()))
                .append(",\"out\":").append(quote(derivedOut(root).toAbsolutePath().normalize().toString()))
                .append(",\"workbooks\":[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            StudioReport.WorkbookItem item = items.get(i);
            json.append("{\"descriptor\":").append(quote(item.descriptor().toString()))
                    .append(",\"table\":").append(quote(item.tableName()))
                    .append(",\"workbook\":").append(quote(item.workbook() == null ? ""
                            : item.workbook().toAbsolutePath().normalize().toString()))
                    .append(",\"products\":").append(stringArray(item.products()))
                    .append('}');
        }
        return json.append("]}").toString();
    }

    /**
     * <b>产物目录的推导规则</b>：{@code export/} 的同级 {@code common_conf/}。
     *
     * <h2>为什么不让用户填</h2>
     * 产物目录不是独立配置，它跟描述符根绑定：描述符根是 {@code platform/export}，
     * 产物就该在 {@code platform/common_conf} —— 让用户填一个自由路径，最常见的后果是
     * 「导到了别处，服务端读的还是旧目录」，而两边都显示成功。
     *
     * <h2>为什么是「同级 common_conf」而不是 {@code <root>/out}</h2>
     * 目录布局要与旧工程对应（{@code export/} 放工作簿与描述符、{@code common_conf/} 放产物）。
     * 若按 {@code <root>/out} 推导，产物会落在 {@code platform/export/out} —— 与约定的
     * {@code platform/common_conf} 差一层，部署时按 {@code common_conf} 找会找不到。
     *
     * <h2>为什么要在祖先里找 {@code export} 而不是直接用「根的同级」</h2>
     * 页面允许把 {@code export/物品} 这种子目录直接当描述符根（它自己就含
     * {@code *.table.xml}，目录选择器还会提示「这个目录下有 N 个描述符，可以直接用」）。
     * 那时「根的同级」= {@code platform/export/common_conf} —— 与 {@code platform/common_conf}
     * 是两个目录，两个都显示成功，服务端却只读其中一个。所以往上找最近的 {@code export}，
     * 以它为锚点。
     *
     * <h2>为什么找不到 {@code export} 锚点时落在「根目录下」而不是「根的同级」</h2>
     * 2026-11-30 修正：原来退回 {@code root 的同级}，于是把描述符根选成 {@code platform}
     * 时产物被推到 {@code G:\c5001D_JDK21\common_conf} —— 跑到了工程目录外面，
     * 而服务端读的是 {@code platform/common_conf}。产物目录必须落在所选目录之内，
     * 否则「选错一层」的代价是文件跑到仓库外面，从页面上看不出来。
     *
     * <h2>为什么不是每个 owner 目录一个产物目录</h2>
     * 服务端只读<b>一个</b>目录（{@code -Dcom.zyd.game.configDir}）。
     * 产物按 owner 分散，部署时还得再合并一次，多一步就多一次漏拷。
     */
    static Path derivedOut(Path root) {
        Path dir = root.toAbsolutePath().normalize();
        // 产物固定落在与 export 同级的 common_conf/server（服务端 -Dcom.zyd.game.configDir 指向它）。
        for (Path current = dir; current != null; current = current.getParent()) {
            Path name = current.getFileName();
            if (name != null && "export".equals(name.toString())) {
                return current.resolveSibling("common_conf").resolve("server");
            }
        }
        return dir.resolve("common_conf").resolve("server");
    }

    /**
     * 列出一个目录下的子目录（供页面选择描述符根）。
     *
     * <p><b>为什么是服务端浏览而不是浏览器的目录选择</b>：{@code <input webkitdirectory>}
     * 只把文件名上传给页面，拿不到真实路径 —— 而真正读 xlsx 的是服务端。
     *
     * <p><b>为什么跳过 {@code target} / {@code node_modules} / {@code out} / {@code common_conf}
     * / 点开头的目录</b>：
     * 它们不可能放工程，列出来只会让人多点几次。跳过 {@code common_conf}（产物目录）还有一个作用：
     * 防止把产物目录本身选成根（那样会扫不到任何 {@code luban.conf}，看起来像「工具坏了」）。
     */
    private static String browseJson(Path dir) throws IOException {
        Path normalized = dir.toAbsolutePath().normalize();
        if (!java.nio.file.Files.isDirectory(normalized)) {
            throw new IllegalArgumentException("目录不存在：" + normalized);
        }
        List<Path> children;
        try (var stream = java.nio.file.Files.list(normalized)) {
            children = stream
                    .filter(java.nio.file.Files::isDirectory)
                    .filter(path -> !path.getFileName().toString().startsWith("."))
                    .filter(path -> !SKIP_DIRS.contains(path.getFileName().toString()))
                    .sorted(java.util.Comparator.comparing(
                            path -> path.getFileName().toString().toLowerCase(java.util.Locale.ROOT)))
                    .toList();
        }
        StringBuilder json = new StringBuilder();
        json.append("{\"path\":").append(quote(normalized.toString()))
                .append(",\"parent\":").append(quote(normalized.getParent() == null ? ""
                        : normalized.getParent().toString()))
                .append(",\"descriptorsHere\":").append(countDescriptors(normalized))
                .append(",\"dirs\":[");
        for (int i = 0; i < children.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            Path child = children.get(i);
            json.append("{\"name\":").append(quote(child.getFileName().toString()))
                    .append(",\"path\":").append(quote(child.toString()))
                    .append(",\"descriptors\":").append(countDescriptors(child))
                    .append('}');
        }
        return json.append("]}").toString();
    }

    /** 该目录下是否直接放着一个 Luban 工程（{@code luban.conf}）；不递归。 */
    private static int countDescriptors(Path dir) {
        try (var stream = java.nio.file.Files.list(dir)) {
            return (int) stream.filter(java.nio.file.Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().equals(StudioBackends.LUBAN_CONF))
                    .count();
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * 静态资源：从 classpath 的 {@code /studio/} 下按路径直取（Vite 的产物：index.html + assets/*）。
     *
     * <p><b>为什么用「按路径取」而不是「列目录」</b>：打包成 jar 之后 classpath 不能列目录，
     * 而 {@code getResourceAsStream} 能按精确路径取到 jar 里的条目。
     *
     * <p><b>为什么先做两道拒绝</b>：{@code ..} 与反斜杠会在 Windows 上绕过前缀判断；
     * 扩展名白名单保证它只能吐出前端产物，不能变成任意文件读取
     * （这个服务能读本机任意 xlsx 已经是必要的，但没必要再多一个「读任意文件」的口子）。
     */
    private static void sendResource(HttpExchange exchange, String path) throws IOException {
        String name = path.substring("/studio/".length());
        if (name.isEmpty()) {
            name = "index.html";
        }
        if (name.contains("..") || name.contains("\\") || name.contains("//")) {
            send(exchange, 404, "application/json; charset=utf-8", "{\"error\":\"非法资源路径\"}");
            return;
        }
        String contentType = contentTypeOf(name);
        if (contentType == null) {
            send(exchange, 404, "application/json; charset=utf-8", "{\"error\":\"没有这个资源\"}");
            return;
        }
        try (InputStream in = ConfigStudioMain.class.getResourceAsStream("/studio/" + name)) {
            if (in == null) {
                send(exchange, 404, "application/json; charset=utf-8",
                        "{\"error\":\"资源缺失：/studio/" + name + "\"}");
                return;
            }
            byte[] bytes = in.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", contentType);
            // 资源名是固定的（config-studio.js / config-studio.css，见 vite.config.mjs），
            // 没有内容哈希可当缓存键，所以一律 no-store：本地工具重下一次在 127.0.0.1 上是毫秒级，
            // 换成长期缓存会让「改了前端重新构建」在浏览器里静默不生效（那是查起来最费劲的一类）。
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    /** 允许从前端产物里取的类型；返回 {@code null} = 不提供。 */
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
        if (name.endsWith(".png")) {
            return "image/png";
        }
        if (name.endsWith(".ico")) {
            return "image/x-icon";
        }
        if (name.endsWith(".woff2")) {
            return "font/woff2";
        }
        if (name.endsWith(".woff")) {
            return "font/woff";
        }
        if (name.endsWith(".ttf")) {
            return "font/ttf";
        }
        return null;
    }

    private static String checkJson(StudioReport.CheckReport report) {
        StringBuilder json = new StringBuilder();
        json.append("{\"ok\":").append(report.ok())
                .append(",\"errorCount\":").append(report.errorCount())
                .append(",\"warningCount\":").append(report.warningCount())
                .append(",\"workbooks\":[");
        for (int i = 0; i < report.workbooks().size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            StudioReport.WorkbookReport workbook = report.workbooks().get(i);
            json.append("{\"descriptor\":").append(quote(workbook.descriptor().toString()))
                    .append(",\"table\":").append(quote(workbook.tableName()))
                    .append(",\"products\":").append(stringArray(workbook.products()))
                    .append(",\"skipped\":").append(stringArray(workbook.skippedSheets()))
                    .append(",\"errors\":").append(problems(workbook.errors()))
                    .append(",\"warnings\":").append(problems(workbook.warnings()))
                    .append('}');
        }
        return json.append("]}").toString();
    }

    private static String exportJson(StudioReport.ExportReport report, Path outDir) {
        StringBuilder json = new StringBuilder();
        json.append("{\"ok\":true,\"outDir\":")
                .append(quote(outDir.toAbsolutePath().normalize().toString()))
                .append(",\"changed\":").append(stringArray(report.changedTables()))
                .append(",\"deltas\":[");
        List<StudioReport.TableDelta> deltas = report.deltas();
        for (int i = 0; i < deltas.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            StudioReport.TableDelta delta = deltas.get(i);
            json.append("{\"table\":").append(quote(delta.table()))
                    .append(",\"oldRows\":").append(delta.oldRows())
                    .append(",\"newRows\":").append(delta.newRows())
                    .append(",\"added\":").append(delta.added())
                    .append(",\"removed\":").append(delta.removed())
                    .append(",\"changed\":").append(delta.changed())
                    .append('}');
        }
        json.append("],\"entries\":[");
        List<StudioReport.ManifestEntry> entries = report.entries();
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            StudioReport.ManifestEntry entry = entries.get(i);
            json.append("{\"table\":").append(quote(entry.table()))
                    .append(",\"file\":").append(quote(entry.file()))
                    .append(",\"rows\":").append(entry.rows())
                    .append(",\"sha256\":").append(quote(entry.sha256()))
                    .append('}');
        }
        return json.append("]}").toString();
    }

    /**
     * 发布结果：产物目录 + 发布目录 + 快照标识 + 每张表的文件/字节数/哈希。
     *
     * <p><b>为什么回快照标识</b>：它与游戏服启动日志里的 {@code snapshot=} 是同一个哈希前缀，
     * 「我发的这一份到底装上没有」可以直接对账，不用猜时间点。
     */
    private static String publishJson(Path outDir, Path target) {
        List<ConfigManifest.Entry> entries = ConfigManifest.read(outDir);
        StringBuilder json = new StringBuilder();
        json.append("{\"ok\":true,\"outDir\":")
                .append(quote(outDir.toAbsolutePath().normalize().toString()))
                .append(",\"publishDir\":").append(quote(target.toString()))
                .append(",\"snapshotId\":")
                .append(quote(ConfigManifest.snapshotId(outDir).substring(0, 12)))
                .append(",\"entries\":[");
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            ConfigManifest.Entry entry = entries.get(i);
            json.append("{\"table\":").append(quote(entry.table()))
                    .append(",\"file\":").append(quote(entry.file()))
                    .append(",\"bytes\":").append(entry.bytes())
                    .append(",\"sha256\":").append(quote(entry.sha256()))
                    .append('}');
        }
        return json.append("]}").toString();
    }

    private static String problems(List<com.zyd.game.config.problem.ConfigProblem> problems) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < problems.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            com.zyd.game.config.problem.ConfigProblem problem = problems.get(i);
            json.append("{\"workbook\":").append(quote(problem.workbook()))
                    .append(",\"sheet\":").append(quote(problem.sheet()))
                    .append(",\"row\":").append(problem.row())
                    .append(",\"column\":").append(quote(problem.column()))
                    .append(",\"value\":").append(quote(problem.value()))
                    .append(",\"message\":").append(quote(problem.message()))
                    .append(",\"severity\":").append(quote(problem.severity().name()))
                    .append('}');
        }
        return json.append(']').toString();
    }

    private static String stringArray(List<String> values) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append(quote(values.get(i)));
        }
        return json.append(']').toString();
    }

    private static String errorJson(String message) {
        return "{\"error\":" + quote(message) + "}";
    }

    /** JSON 字符串：转义引号、反斜杠与控制字符（路径里出现中文/反斜杠是常态）。 */
    private static String quote(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder text = new StringBuilder(value.length() + 8);
        text.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> text.append("\\\"");
                case '\\' -> text.append("\\\\");
                case '\n' -> text.append("\\n");
                case '\r' -> text.append("\\r");
                case '\t' -> text.append("\\t");
                default -> {
                    if (c < 0x20) {
                        text.append(String.format("\\u%04x", (int) c));
                    } else {
                        text.append(c);
                    }
                }
            }
        }
        return text.append('"').toString();
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> options = new LinkedHashMap<>();
        for (String arg : args) {
            if (!arg.startsWith("--") || !arg.contains("=")) {
                continue;
            }
            int at = arg.indexOf('=');
            options.put(arg.substring(2, at).trim(), arg.substring(at + 1).trim());
        }
        return options;
    }

    private static int intOption(Map<String, String> options, String key, int defaultValue) {
        String text = options.get(key);
        if (text == null || text.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--" + key + " 必须是整数（实际「" + text + "」）");
        }
    }

    /** 供用例引用：服务端读取的页面资源名。 */
    static final String PAGE_RESOURCE = "/studio/index.html";

    /** 目录选择时跳过的名字：不可能放描述符，列出来只会让人多点几次。 */
    private static final java.util.Set<String> SKIP_DIRS =
            java.util.Set.of("target", "node_modules", "build", "out", "common_conf");
}
