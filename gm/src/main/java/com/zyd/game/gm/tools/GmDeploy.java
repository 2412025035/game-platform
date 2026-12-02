package com.zyd.game.gm.tools;

import java.io.Console;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.yaml.snakeyaml.Yaml;

import com.zyd.game.gm.security.GmOperatorTable;
import com.zyd.game.gm.security.GmSecurityProperties;

/**
 * 部署工具：把「解压后怎么起」从一堆手工步骤变成三个子命令。
 *
 * <p><b>为什么要有它</b>：部署包里的脚本只能定位目录、拼 JVM 参数；而真正的部署动作是
 * 「生成口令摘要 → 写一份能通过启动校验的配置」。这两件事都涉及口令与 YAML 转义，
 * 交给 shell 做只有两种结果：要么口令进 shell 历史、要么引号转义把配置写坏。
 * 所以把它们放进 Java（可测试），脚本只负责转交参数。
 *
 * <p><b>子命令</b>：
 * <ul>
 * <li>{@code init}：写 {@code conf/application.yml}。写出前先跑服务端同一套校验
 * （{@link GmOperatorTable#from}），保证「初始化成功」等于「进程起得来」；</li>
 * <li>{@code hash}：生成 {@code {bcrypt}} 摘要（复用 {@link GmPasswordHash#hashOf}）；</li>
 * <li>{@code check}：检查部署布局与配置，打印 OK / WARN / FAIL 清单。</li>
 * </ul>
 *
 * <p><b>为什么默认关闭审计</b>：{@code init} 没有库连接信息时，只能二选一 ——
 * 写一个连不上的 URL（启动就崩）或显式关闭并告警。这里选后者：在 stderr 打一条 WARN，
 * 并在生成的配置里写清「生产必须配置」。这是<b>显式</b>决定，不是静默降级；
 * 提供 {@code --audit-url} 就会写成 {@code enabled: true}。
 *
 * <p><b>输出走 stdout/stderr</b>：这是命令行工具的「产物」，与服务的日志通道无关
 * （服务里禁止 {@code System.out} 打日志，那条规则针对的是运行期进程）。
 *
 * <p><b>并发</b>：单次命令行调用，不共享状态。
 */
public final class GmDeploy {

    static final int EXIT_OK = 0;
    static final int EXIT_USAGE = 2;
    static final int EXIT_REFUSED = 4;
    static final int EXIT_FAILED = 5;

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != EXIT_OK) {
            // 非零退出码让部署脚本/流水线能判断成败；0 时直接返回，避免干扰调用方。
            System.exit(code);
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args == null || args.length == 0) {
            usage(err);
            return EXIT_USAGE;
        }
        String command = args[0];
        List<String> rest = List.of(args).subList(1, args.length);
        try {
            return switch (command) {
                case "init" -> init(rest, out, err);
                case "hash" -> hash(rest, out, err);
                case "check" -> check(rest, out, err);
                case "help", "--help", "-h" -> {
                    usage(out);
                    yield EXIT_OK;
                }
                default -> {
                    err.println("未知子命令：" + command);
                    usage(err);
                    yield EXIT_USAGE;
                }
            };
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            return EXIT_USAGE;
        } catch (IllegalStateException e) {
            // GmOperatorTable 的校验消息本身就是给人看的修复指引，原样输出。
            err.println("配置校验失败：" + e.getMessage());
            return EXIT_USAGE;
        } catch (IOException e) {
            err.println("文件操作失败：" + e.getMessage());
            return EXIT_FAILED;
        }
    }

    // ------------------------------------------------------------------ init

    static int init(List<String> args, PrintStream out, PrintStream err) throws IOException {
        Options options = Options.parse(args);
        Path home = homeOf(options);
        Path confDir = home.resolve("conf");
        Path confFile = confDir.resolve("application.yml");

        boolean force = options.has("force");
        if (Files.exists(confFile) && !force) {
            err.println("已存在 " + confFile + "（不覆盖）。要重写请加 --force。");
            return EXIT_REFUSED;
        }

        String username = options.firstOrDefault("operator", "ops");
        List<String> roles = options.all("role");
        if (roles.isEmpty()) {
            // 运维通常两样都要：只读能看，写能发物品/改参数。少配一个的表现是「按钮点了 403」。
            roles = List.of("GM_VIEWER", "GM_OPERATOR");
        }
        String passwordHash = resolvePasswordHash(options, err);
        List<String> origins = parseOrigins(options.all("cors-origin"));
        Audit audit = resolveAudit(options);

        // 先按服务端同一套规则校验：写出一份启动时会被拒绝的配置，比不写更糟。
        GmSecurityProperties.Operator operator =
                new GmSecurityProperties.Operator(username, passwordHash, roles, null);
        GmOperatorTable.from(new GmSecurityProperties(List.of(operator),
                new GmSecurityProperties.Cors(origins)));

        Files.createDirectories(confDir);
        Files.writeString(confFile, renderYaml(username, passwordHash, roles, origins, audit),
                StandardCharsets.UTF_8);

        out.println("已写入 " + confFile);
        if (!audit.enabled()) {
            err.println("WARN: 未提供 --audit-url，已关闭审计（gm.audit.enabled=false）。"
                    + "生产环境必须配置审计库，否则被拒绝的请求与操作都不留记录。");
        }
        out.println();
        out.println("下一步：");
        out.println("  " + home.resolve("bin/gm.sh") + "   （Windows: bin\\gm.bat）");
        out.println("  前端：把 web/ 交给 nginx（同源样例 nginx/gm.conf.example），或见 README.md 的本机试跑");
        return EXIT_OK;
    }

    private static String resolvePasswordHash(Options options, PrintStream err) {
        String hash = options.first("password-hash");
        String plain = options.first("password");
        if (hash != null && plain != null) {
            throw new IllegalArgumentException("--password 与 --password-hash 只能给一个");
        }
        if (hash != null) {
            String trimmed = hash.trim();
            if (!trimmed.startsWith("{")) {
                throw new IllegalArgumentException(
                        "--password-hash 必须是 {bcrypt}$2a$... 整串（含花括号前缀），实际：" + trimmed);
            }
            return trimmed;
        }
        if (plain == null) {
            Console console = System.console();
            if (console == null) {
                throw new IllegalArgumentException(
                        "没有 --password，且当前不是交互终端。请用 --password=... 或 --password-hash=...");
            }
            char[] chars = console.readPassword("操作员口令（不回显）: ");
            if (chars == null || chars.length == 0) {
                throw new IllegalArgumentException("口令为空");
            }
            plain = new String(chars);
        }
        if (plain.isEmpty()) {
            throw new IllegalArgumentException("口令为空");
        }
        err.println("WARN: --password 会进入 shell 历史与进程列表；生产建议省略它改用交互输入，"
                + "或直接传 --password-hash。");
        return GmPasswordHash.hashOf(plain);
    }

    private static List<String> parseOrigins(List<String> rawValues) {
        Set<String> origins = new LinkedHashSet<>();
        for (String raw : rawValues) {
            for (String part : raw.split(",")) {
                String origin = part.trim();
                if (origin.isEmpty()) {
                    continue;
                }
                if ("*".equals(origin)) {
                    throw new IllegalArgumentException(
                            "allowed-origins 不能是 *：带凭据的跨域请求不接受通配来源");
                }
                URI uri;
                try {
                    uri = new URI(origin);
                } catch (Exception e) {
                    throw new IllegalArgumentException("跨域来源不是合法 URI：" + origin);
                }
                String scheme = uri.getScheme();
                if (!"http".equals(scheme) && !"https".equals(scheme)) {
                    throw new IllegalArgumentException("跨域来源必须以 http:// 或 https:// 开头：" + origin);
                }
                if (uri.getHost() == null || uri.getHost().isBlank()) {
                    throw new IllegalArgumentException("跨域来源缺少主机：" + origin);
                }
                String path = uri.getRawPath();
                if (path != null && !path.isEmpty() && !"/".equals(path)) {
                    throw new IllegalArgumentException("跨域来源不要带路径（只写协议 + 主机 + 端口）：" + origin);
                }
                if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
                    throw new IllegalArgumentException("跨域来源不要带查询串或片段：" + origin);
                }
                // 浏览器发出的 Origin 头不带结尾斜杠，配置里带了就永远匹配不上。
                origins.add(origin.endsWith("/") ? origin.substring(0, origin.length() - 1) : origin);
            }
        }
        return List.copyOf(origins);
    }

    private static Audit resolveAudit(Options options) {
        String url = options.first("audit-url");
        if (url == null || url.isBlank()) {
            return new Audit(false, null, null, null);
        }
        return new Audit(true, url.trim(),
                options.firstOrDefault("audit-user", ""),
                options.firstOrDefault("audit-password", ""));
    }

    private static String renderYaml(String username, String passwordHash, List<String> roles,
                                     List<String> origins, Audit audit) {
        StringBuilder yaml = new StringBuilder();
        yaml.append("# 由 gm-tool init 生成（").append(Instant.now()).append("）。\n");
        yaml.append("# 手工维护也可以：模板见 conf/application.yml.example。\n");
        yaml.append("# 本文件含口令摘要（以及可选的库口令），请限制读权限（Linux: chmod 600）。\n\n");
        yaml.append("gm:\n");
        yaml.append("  security:\n");
        yaml.append("    operators:\n");
        yaml.append("      - username: ").append(quote(username)).append('\n');
        yaml.append("        password: ").append(quote(passwordHash)).append('\n');
        yaml.append("        roles:\n");
        for (String role : roles) {
            yaml.append("          - ").append(quote(role)).append('\n');
        }
        yaml.append("    cors:\n");
        if (origins.isEmpty()) {
            yaml.append("      allowed-origins: []\n");
        } else {
            yaml.append("      allowed-origins:\n");
            for (String origin : origins) {
                yaml.append("        - ").append(quote(origin)).append('\n');
            }
        }
        yaml.append("  audit:\n");
        if (!audit.enabled()) {
            yaml.append("    # 本次初始化没有提供审计库：显式关闭。生产必须配置。\n");
            yaml.append("    enabled: false\n");
        } else {
            yaml.append("    enabled: true\n");
            yaml.append("    jdbc:\n");
            yaml.append("      url: ").append(quote(audit.url())).append('\n');
            yaml.append("      username: ").append(quote(audit.user())).append('\n');
            yaml.append("      password: ").append(quote(audit.password())).append('\n');
            yaml.append("      driver: \"\"\n");
        }
        return yaml.toString();
    }

    /**
     * YAML 双引号字符串：转义反斜杠与引号，控制字符用 \\u 形式。
     *
     * <p>为什么不直接用 SnakeYAML 的 dump：它会把整份文档重排（注释全丢），
     * 而部署配置的价值有一半在注释里。这里只写自己生成的那几个值，格式可控。
     */
    private static String quote(String value) {
        StringBuilder quoted = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> quoted.append("\\\\");
                case '"' -> quoted.append("\\\"");
                case '\n' -> quoted.append("\\n");
                case '\r' -> quoted.append("\\r");
                case '\t' -> quoted.append("\\t");
                default -> {
                    if (c < 0x20) {
                        quoted.append(String.format("\\u%04x", (int) c));
                    } else {
                        quoted.append(c);
                    }
                }
            }
        }
        return quoted.append('"').toString();
    }

    // ------------------------------------------------------------------ hash

    static int hash(List<String> args, PrintStream out, PrintStream err) {
        Options options = Options.parse(args);
        String plain = options.first("password");
        if (plain == null && options.positional().size() == 1) {
            // 允许 `gm-tool hash <明文>`：一次性命令，少敲几个字符；多处给值按参数错误处理。
            plain = options.positional().get(0);
        }
        if (plain == null || plain.isEmpty()) {
            err.println("用法: gm-tool hash <明文口令>   或   gm-tool hash --password=...");
            return EXIT_USAGE;
        }
        out.println(GmPasswordHash.hashOf(plain));
        return EXIT_OK;
    }

    // ------------------------------------------------------------------ check

    static int check(List<String> args, PrintStream out, PrintStream err) throws IOException {
        Options options = Options.parse(args);
        Path home = homeOf(options);

        boolean failed = false;
        failed |= report(out, Files.isRegularFile(home.resolve("gm.jar")), Level.FAIL,
                "gm.jar", "后端 jar（部署包根目录）");
        Path conf = home.resolve("conf/application.yml");
        boolean confExists = Files.isRegularFile(conf);
        failed |= report(out, confExists, Level.FAIL,
                "conf/application.yml", "外部配置（先跑 gm-tool init）");
        // 前后端可以分开部署：本机没有 web/ 只是提醒，不是失败。
        report(out, Files.isRegularFile(home.resolve("web/index.html")), Level.WARN,
                "web/index.html", "前端产物（拆开部署时由静态托管机提供）");
        if (confExists) {
            failed |= checkConfig(conf, out);
        }
        return failed ? 1 : EXIT_OK;
    }

    private static boolean checkConfig(Path conf, PrintStream out) throws IOException {
        Map<?, ?> root;
        try {
            root = asMap(new Yaml().load(Files.readString(conf, StandardCharsets.UTF_8)));
        } catch (RuntimeException e) {
            out.println("[FAIL] conf/application.yml 不是合法 YAML：" + e.getMessage());
            return true;
        }
        Map<?, ?> security = asMap(asMap(asMap(root).get("gm")).get("security"));
        List<?> operators = asList(security == null ? null : security.get("operators"));

        boolean failed = false;
        if (operators == null || operators.isEmpty()) {
            out.println("[FAIL] gm.security.operators 为空：进程会拒绝启动");
            failed = true;
        } else {
            for (Object item : operators) {
                Map<?, ?> operator = asMap(item);
                Object usernameValue = operator.get("username");
                String username = usernameValue == null ? "" : String.valueOf(usernameValue);
                Object passwordValue = operator.get("password");
                String password = passwordValue == null ? "" : String.valueOf(passwordValue);
                if (username.isBlank()) {
                    out.println("[FAIL] 操作员缺少 username");
                    failed = true;
                } else if (!password.startsWith("{")) {
                    out.println("[FAIL] 操作员 " + username + " 的 password 不是 {bcrypt} 摘要");
                    failed = true;
                } else if (password.startsWith("{noop}")) {
                    out.println("[FAIL] 操作员 " + username + " 用了 {noop}（等于明文口令）");
                    failed = true;
                } else if (asList(operator.get("roles")) == null || asList(operator.get("roles")).isEmpty()) {
                    out.println("[FAIL] 操作员 " + username + " 没有 roles");
                    failed = true;
                } else {
                    out.println("[OK]   操作员 " + username + " roles=" + operator.get("roles"));
                }
            }
        }

        Map<?, ?> cors = asMap(security == null ? null : security.get("cors"));
        Object origins = cors == null ? null : cors.get("allowed-origins");
        if (origins != null && !(origins instanceof List)) {
            out.println("[FAIL] gm.security.cors.allowed-origins 必须是列表");
            failed = true;
        } else {
            out.println("[OK]   跨域来源 " + (origins == null ? "（未配置：只接受同源）" : origins));
        }

        Map<?, ?> audit = asMap(asMap(asMap(root).get("gm")).get("audit"));
        Object enabled = audit == null ? null : audit.get("enabled");
        if (Boolean.TRUE.equals(enabled)) {
            Map<?, ?> jdbc = asMap(audit.get("jdbc"));
            String url = jdbc == null ? "" : String.valueOf(jdbc.get("url") == null ? "" : jdbc.get("url"));
            if (url.isBlank()) {
                out.println("[FAIL] 审计已开启但 gm.audit.jdbc.url 为空：进程会拒绝启动");
                failed = true;
            } else {
                out.println("[OK]   审计已开启 " + url);
            }
        } else {
            out.println("[WARN] 审计已关闭：被拒绝的请求与操作不会留记录（生产必须开启）");
        }
        return failed;
    }

    private static boolean report(PrintStream out, boolean ok, Level levelWhenMissing,
                                  String what, String detail) {
        if (ok) {
            out.println("[OK]   " + what + " — " + detail);
            return false;
        }
        out.println("[" + levelWhenMissing + "] " + what + " — 缺失：" + detail);
        return levelWhenMissing == Level.FAIL;
    }

    private static Path homeOf(Options options) {
        Path home = Path.of(options.firstOrDefault("home", ".")).toAbsolutePath().normalize();
        if (!Files.isDirectory(home)) {
            throw new IllegalArgumentException("--home 不存在或不是目录：" + home);
        }
        return home;
    }

    private static Map<?, ?> asMap(Object value) {
        return value instanceof Map<?, ?> map ? map : Map.of();
    }

    private static List<?> asList(Object value) {
        return value instanceof List<?> list ? list : null;
    }

    private static void usage(PrintStream out) {
        out.println("GM 部署工具。子命令：");
        out.println("  init   --password=... [--operator=ops] [--role=GM_VIEWER]... [--cors-origin=...]...");
        out.println("         [--audit-url=... [--audit-user=...] [--audit-password=...]] [--home=.] [--force]");
        out.println("         写 conf/application.yml（已存在时拒绝覆盖，--force 才重写）");
        out.println("  hash   <明文口令> | --password=...");
        out.println("         生成 gm.security.operators[*].password 的 {bcrypt} 摘要");
        out.println("  check  [--home=.]");
        out.println("         检查部署布局与配置，打印 OK / WARN / FAIL 清单");
        out.println();
        out.println("示例：");
        out.println("  bin/gm-tool.sh init --password=change-me");
        out.println("  bin/gm-tool.sh init --password-hash=\"{bcrypt}$2a$10$...\" --cors-origin=https://gm.example.com");
        out.println("  bin/gm-tool.sh check");
    }

    private enum Level {
        FAIL, WARN
    }

    private record Audit(boolean enabled, String url, String user, String password) {
    }

    /** 极简 {@code --key=value} 解析：不做位置参数与选项混排，保持可预测。 */
    record Options(Map<String, List<String>> values, Set<String> flags, List<String> positional) {

        static Options parse(List<String> args) {
            Map<String, List<String>> values = new LinkedHashMap<>();
            Set<String> flags = new LinkedHashSet<>();
            List<String> positional = new ArrayList<>();
            for (String arg : args) {
                if (arg == null || arg.isEmpty()) {
                    continue;
                }
                if (!arg.startsWith("--")) {
                    positional.add(arg);
                    continue;
                }
                String body = arg.substring(2);
                int equals = body.indexOf('=');
                if (equals < 0) {
                    if (body.equals("force") || body.equals("help")) {
                        flags.add(body);
                    } else {
                        throw new IllegalArgumentException(
                                "选项 --" + body + " 需要值（写成 --" + body + "=...）");
                    }
                } else {
                    values.computeIfAbsent(body.substring(0, equals), key -> new ArrayList<>())
                            .add(body.substring(equals + 1));
                }
            }
            return new Options(values, flags, positional);
        }

        String first(String key) {
            List<String> all = values.get(key);
            return all == null || all.isEmpty() ? null : all.get(0);
        }

        String firstOrDefault(String key, String defaultValue) {
            String value = first(key);
            return value == null || value.isEmpty() ? defaultValue : value;
        }

        List<String> all(String key) {
            return values.getOrDefault(key, List.of());
        }

        boolean has(String flag) {
            return flags.contains(flag);
        }
    }
}
