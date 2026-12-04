package com.zyd.game.sql.console;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <b>离线 SQL 控制台的入口</b>：解析参数、组装状态文件、起本地服务、打开浏览器。
 *
 * <h2>用法</h2>
 * <pre>{@code
 * java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
 *      -cp "tools/sql-console/target/classes;tools/sql-console/target/cp.txt" \
 *      com.zyd.game.sql.console.SqlConsoleMain \
 *      --port=8766 \
 *      --state=C:/work/sql-console-state
 * }</pre>
 *
 * <h2>参数</h2>
 * <ul>
 *   <li>{@code --port=<N>}（缺省 {@value #DEFAULT_PORT}）：监听端口，只绑 {@code 127.0.0.1}；</li>
 *   <li>{@code --state=<dir>}（缺省 {@code ~/.zyd-sql-console}）：连接配置（{@code profiles.json}）
 *       与执行历史（{@code history.json}）的目录；</li>
 *   <li>{@code --max-rows=<N>}（缺省 {@value #DEFAULT_MAX_ROWS}）：<b>页面预览</b>每个结果集最多取回
 *       多少行（页面分批渲染，不一次铺满 DOM）；<b>不影响导出</b> —— 导出会重新执行那条查询并
 *       流式写出全部行；</li>
 *   <li>{@code --timeout-seconds=<N>}（缺省 {@value #DEFAULT_TIMEOUT_SECONDS}，{@code 0} = 不限制）：
 *       单条语句超时；</li>
 *   <li>{@code --no-browser}：不自动打开浏览器；</li>
 *   <li>{@code --help}：打印用法。</li>
 * </ul>
 *
 * <h2>退出码</h2>
 * <ul>
 *   <li>{@code 0}：正常启动（Ctrl+C 结束）；</li>
 *   <li>{@code 2}：参数错误；</li>
 *   <li>{@code 1}：端口被占用等启动失败。</li>
 * </ul>
 *
 * <p><b>并发</b>：主线程只负责装配；请求处理在 {@link SqlConsoleServer} 的线程池里。
 */
public final class SqlConsoleMain {

    static final int DEFAULT_PORT = 8766;
    static final int DEFAULT_MAX_ROWS = 10000;
    static final int DEFAULT_TIMEOUT_SECONDS = 30;

    private SqlConsoleMain() {
    }

    public static void main(String[] args) {
        // slf4j 2.x 在没有 provider 时会往 stderr 打三行警告（No SLF4J providers were found ...），
        // 使用者会把它当成工具报错。本工具不配日志框架（驱动日志对使用者没有意义），
        // 所以把 slf4j 自身的诊断压到 ERROR —— 必须在驱动加载之前设置（首次连库时才加载）。
        if (System.getProperty("slf4j.internal.verbosity") == null) {
            System.setProperty("slf4j.internal.verbosity", "ERROR");
        }

        Map<String, String> options = parse(args);
        if (options.containsKey("help")) {
            printUsage();
            return;
        }
        int port;
        int maxRows;
        int timeoutSeconds;
        try {
            port = intOption(options, "port", DEFAULT_PORT, 1, 65535);
            maxRows = intOption(options, "max-rows", DEFAULT_MAX_ROWS, 1, 100_000);
            timeoutSeconds = intOption(options, "timeout-seconds", DEFAULT_TIMEOUT_SECONDS, 0, 3600);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            printUsage();
            System.exit(2);
            return;
        }

        Path stateDir = options.containsKey("state")
                ? Path.of(options.get("state"))
                : Path.of(System.getProperty("user.home"), ".zyd-sql-console");
        stateDir = stateDir.toAbsolutePath().normalize();

        SqlConsoleService service = new SqlConsoleService(
                new ProfileStore(stateDir.resolve("profiles.json")),
                new HistoryStore(stateDir.resolve("history.json")),
                new ResultIndex(),
                new JdbcSqlSessions(),
                new OpsDdlService(),
                maxRows,
                timeoutSeconds);

        HttpServer server;
        try {
            server = SqlConsoleServer.start(port, service);
        } catch (IOException e) {
            System.err.println("起不了本地服务（端口 " + port + " 被占用？）：" + e.getMessage()
                    + "；用 --port=<其它端口> 换一个");
            service.close();
            System.exit(1);
            return;
        }

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        System.out.println("SQL 控制台已启动：" + url);
        System.out.println("状态目录：" + stateDir);
        System.out.println("口令：按每条连接的「记住口令」设置明文保存在 "
                + stateDir.resolve("profiles.json") + "（取消勾选则只留在内存里）");
        System.out.println("关闭：Ctrl+C");

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(0);
            service.close();
        }, "sql-console-shutdown"));

        if (!options.containsKey("no-browser")) {
            openBrowser(url);
        }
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

    private static Map<String, String> parse(String[] args) {
        Map<String, String> options = new LinkedHashMap<String, String>();
        for (String arg : args) {
            if (arg == null || arg.isBlank()) {
                continue;
            }
            if (!arg.startsWith("--")) {
                throw new IllegalArgumentException("不认识的参数：" + arg + "（参数都以 -- 开头）");
            }
            String body = arg.substring(2);
            int at = body.indexOf('=');
            if (at < 0) {
                options.put(body, "true");
            } else {
                options.put(body.substring(0, at), body.substring(at + 1));
            }
        }
        return options;
    }

    private static int intOption(Map<String, String> options, String key, int fallback,
                                 int min, int max) {
        String raw = options.get(key);
        if (raw == null) {
            return fallback;
        }
        int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--" + key + " 不是整数：" + raw);
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException("--" + key + " 超出范围 " + min + "~" + max + "：" + value);
        }
        return value;
    }

    private static void printUsage() {
        System.out.println("用法：java -cp <classpath> com.zyd.game.sql.console.SqlConsoleMain [选项]");
        System.out.println();
        System.out.println("  --port=<N>              监听端口（缺省 " + DEFAULT_PORT + "，只绑 127.0.0.1）");
        System.out.println("  --state=<目录>          配置与历史的目录（缺省 ~/.zyd-sql-console）");
        System.out.println("  --max-rows=<N>          页面预览每个结果集最多取回多少行（缺省 "
                + DEFAULT_MAX_ROWS + "；导出不受此限制）");
        System.out.println("  --timeout-seconds=<N>   单条语句超时秒数（缺省 " + DEFAULT_TIMEOUT_SECONDS
                + "，0 = 不限制）");
        System.out.println("  --no-browser            不自动打开浏览器");
        System.out.println("  --help                  打印本说明");
        System.out.println();
        System.out.println("示例：");
        System.out.println("  start-sql-console.cmd -Port 9000 -State D:\\tmp\\sql-console");
    }
}
