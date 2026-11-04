package com.zyd.game.windowbench.fleet;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 压测舰队的配置：压谁、压多少、怎么压。
 * <p>
 * 用 <b>XML</b>（不是自定义行式语法），因为这份东西是给人改、要进版本库、要被审查的：
 * 有 schema 感知、有转义规则、IDE 能校验、出错时能给出带行号的位置。
 *
 * <h2>文件长什么样</h2>
 * <pre>{@code
 * <?xml version="1.0" encoding="UTF-8"?>
 * <fleet name="local-stub">
 *   <gateway transport="websocket" host="127.0.0.1" port="9100" path="/ws" ioThreads="2"/>
 *   <login zoneId="1001" accountPrefix="bench" clientVersion="1.0.0-bench" timeoutMs="10000"/>
 *   <run players="200" script="sworn-read" durationSeconds="60" loginStaggerMs="5"
 *        thinkTimeMs="0" iterationsPerPlayer="0" threads="0"
 *        reconnect="true" maxReconnectAttempts="3"/>
 *   <results directory="results"/>
 * </fleet>
 * }</pre>
 *
 * <h2>为什么要有"错峰登录"这个参数</h2>
 * 几百个虚拟玩家同一瞬间建连登录，测出来的是"接受连接的队列长度"和"登录风暴"，
 * 不是稳态承载量。<b>慢启动</b>（{@code loginStaggerMs}）模拟玩家陆续上线的真实节奏，
 * 让稳态区间里的数字有意义。同时保留"风暴模式"（{@code loginStaggerMs=0}）
 * 用来专门量登录风暴 —— 两种都是有用的，但<b>不能混着看</b>。
 */
public final class FleetConfig {

    /**
     * 载体协议：{@code websocket}（默认）与 {@code udp}（裸 UDP，2026-10-15 加）。
     * 换/加协议时在这里加一个取值，并在
     * {@link com.zyd.game.windowbench.client.TransportSelector} 里加一个分支即可 ——
     * 虚拟玩家、脚本、指标一行都不用改。
     */
    public static final String TRANSPORT_WEBSOCKET = "websocket";

    /** 裸 UDP 载体（见 {@link com.zyd.game.windowbench.client.UdpTransport}）。 */
    public static final String TRANSPORT_UDP = "udp";

    /**
     * 属性值 {@code auto}：表示"从 msWorkspaceConfig.xml / resource 库推导"。
     * <p>
     * 让 {@code host} / {@code port} / {@code zoneId} 支持 auto 是为了消除一整类
     * "抄错一个数字"的失误：手工抄端口会连到 RMI 端口上（也能建 TCP 连接，只是握手就断），
     * 手工猜 zoneId 会"连上了但登录被业务拒绝"。这两种症状都极易被误读成"服务器扛不住"。
     */
    public static final String AUTO = "auto";

    private String name = "fleet";
    private String transport = TRANSPORT_WEBSOCKET;
    private String host = "127.0.0.1";
    private int port = 9100;
    private String path = "/ws";
    private int ioThreads = 2;
    /** 端口写成 {@code auto} 时为 true：由 msWorkspaceConfig.xml 的 TCPSeverPort 填充。 */
    private boolean portAuto;
    /** zoneId 写成 {@code auto} 时为 true：由 resource 库的 ZoneConfig 解析。 */
    private boolean zoneIdAuto;

    private int zoneId = 1001;
    private String accountPrefix = "bench";
    private String clientVersion = "1.0.0-bench";
    private Duration requestTimeout = Duration.ofSeconds(10);
    private Duration loginTimeout = Duration.ofSeconds(15);

    private int players = 1;
    /**
     * 默认脚本名。
     * <p>
     * 这里写字面量而不是 {@code Scripts.IDLE.name()}：{@code fleet} 不能反向引用
     * {@code fleet.script}（脚本住在那，会形成包级循环），而 {@code Scripts} 现在
     * <b>只有表、没有常量</b>（见 {@link Scripts} 的类注释）。
     * 名字拼错由 {@link #validate()} 拦住（它查的就是 {@link Scripts}）。
     */
    private String script = "idle";
    private Duration duration = Duration.ofSeconds(30);
    private int iterationsPerPlayer = 0;
    private long loginStaggerMs = 0;
    /**
     * <b>爬坡段时长</b>：从启动到"稳态窗口开始"的那一段。{@code null} = auto。
     * <p>
     * 为什么要分段：稳态窗口若从"进程启动"起算，登录慢的档位里窗口大部分时间在等人上线，
     * 报出来的"吞吐"只覆盖实际跑起来的那部分，读者却会把它当成"N 个玩家同时在线的吞吐"。
     * 分段之后：爬坡段单独出数；稳态段从 {@code rampUp} 起算、跑满 {@code duration}；
     * 而稳态段里<b>继续登录的新人照常计入</b> —— 真实场景就是"登录与业务并存"，
     * 把后登录的玩家排除掉会得到一个现实里不存在的干净窗口。
     * <p>
     * auto = {@code loginStaggerMs × players}：错峰铺开的理论时长，也就是"最后一个玩家
     * 有机会开始登录"的时刻。显式给 0 = 不分段（旧口径）。
     */
    private Duration rampUp;
    private long thinkTimeMs = 0;
    /**
     * <b>每轮末尾连续补发几条轻请求</b>（默认 0 = 不补）。
     * <p>
     * 存在的理由：真实客户端是<b>串行</b>的，所以请求密度 = {@code 1 / Σ(每轮各条延迟)}，
     * 而 Σ 由服务端决定 —— 光加玩家数只能线性放大，"单玩家密度"上不去。
     * 真实客户端提高密度的方式是<b>在重请求之后连续发一串轻请求</b>
     * （打开界面、状态同步、自动刷新），这个开关就是模拟它。
     * <p>
     * <b>它提的不是 Actor 侧的压力</b>：轻请求走读模型，一条消息都不进 Actor 模块。
     * 报告里会写明这一点，见 {@code SwornReadPath#burstLightReads}。
     */
    private int burstPerRound = 0;

    /**
     * 支持"每轮末尾补发轻读"的脚本：必须是<b>读型</b>（玩家全程留在队里）。
     * <p>
     * 为什么这里写死<b>名字</b>而不是查脚本自身：{@link #validate()} 属于配置层，
     * 而"这个脚本支持突发吗"要问 {@link PlayerScript#burstDescription()} —— 那是脚本层的事实。
     * 配置层认识脚本<b>名字</b>（注册表 {@link Scripts} 就在本包），但<b>不</b>认识脚本实现
     * （实现住在 {@code fleet.script}，反向引用会形成包级循环）。于是这里只能写字面量，
     * 用一条用例守住它与 {@code burstDescription()} 不漂移
     * （{@code FleetConfigTest#burstWhitelistMatchesScriptsThatDeclareBurst}）。
     * <p>
     * 为什么这条校验必须留在配置层：{@code --burst} 用错脚本的表现是"每一轮都多一次
     * {@code 176005} 业务拒绝"，报告上看像脚本坏了。要把它变成一条<b>连接服务端之前</b>
     * 就能看到的配置错误，只能在配置校验里做。
     */
    static final java.util.Set<String> SUPPORTS_BURST = java.util.Set.of("sworn-read", "sworn-ready");
    private int threads = 0;
    private boolean reconnect = true;
    private int maxReconnectAttempts = 3;

    /**
     * <b>登录并发上限</b>：同一时刻最多有多少个"登录请求在途"。0 = 不限。
     * <p>
     * 默认 8，理由见 {@code PlayerFleet} 的登录限流一节：
     * {@code loginStaggerMs} 只控制<b>起点</b>间隔，而单次登录要 1~2 秒，
     * 所以 100ms 错峰跑 100 个玩家仍有约 20 个登录同时在途 —— 服务端登录限流直接打满
     * （{@code 2056 登录繁忙}）。真正该限的是"在途登录数"，不是起点间隔。
     */
    private int maxConcurrentLogins = 8;

    /**
     * 登录尝试失败后、<b>重试同一账号</b>之前的最小间隔（默认 5 秒）。
     * <p>
     * 为什么不能立刻重试：登录超时不代表服务端没办成 —— 实测就是客户端等满 10 秒超时后立刻重试，
     * 而第一次其实已经在服务端登上了，于是第二次把第一次顶下线（{@code 2006 被抢先登录}）。
     * 等一段再试，给服务端把那个半截会话清掉的时间。
     */
    private long loginRetryCooldownMs = 5_000;

    /**
     * 账号池文件；{@code null} = 不用池（沿用"每轮拼新账号名"的老行为）。
     * <p>
     * 开了池之后账号身份跨轮次稳定，登录阶段就不再是"100 个新号第一次进游戏"。
     */
    private Path accountPoolFile;

    /**
     * 账号归还后多久才可再次发放（默认 30 秒）。
     * <p>
     * 目的与 {@link #loginRetryCooldownMs} 相同，只是作用范围更宽：
     * 哪怕是<b>上一轮</b>用过的号，也要等它的服务端会话清掉再发。
     */
    private long accountCooldownMs = 30_000;

    private Path resultsDirectory = Path.of("results");

    private FleetConfig() {
    }

    /**
     * 从 classpath 资源加载（默认 {@code windowbench/fleet.xml}）。
     */
    public static FleetConfig loadDefault() {
        try (InputStream in = FleetConfig.class.getClassLoader()
                .getResourceAsStream("windowbench/fleet.xml")) {
            if (in == null) {
                throw new IllegalStateException("classpath 上找不到 windowbench/fleet.xml");
            }
            return parse(in, "windowbench/fleet.xml");
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读取 windowbench/fleet.xml 失败", e);
        }
    }

    /**
     * 从文件加载。
     */
    public static FleetConfig load(Path file) {
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("配置不存在: " + file.toAbsolutePath());
        }
        try (InputStream in = Files.newInputStream(file)) {
            return parse(in, file.toString());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读取配置失败: " + file, e);
        }
    }

    private static FleetConfig parse(InputStream in, String source) {
        Document document;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            document = builder.parse(in);
        } catch (Exception e) {
            throw new IllegalStateException("解析配置失败: " + source + "（" + e.getMessage() + "）", e);
        }
        Element root = document.getDocumentElement();
        if (!"fleet".equals(root.getTagName())) {
            throw new IllegalStateException(source + " 的根元素应是 <fleet>，实际是 <" + root.getTagName() + ">");
        }
        FleetConfig config = new FleetConfig();
        config.name = attrOr(root, "name", config.name);

        Element gateway = child(root, "gateway", source);
        if (gateway != null) {
            config.transport = attrOr(gateway, "transport", config.transport);
            config.host = attrOr(gateway, "host", config.host);
            String rawPort = attrOr(gateway, "port", String.valueOf(config.port));
            if (AUTO.equalsIgnoreCase(rawPort)) {
                config.portAuto = true;
                config.port = 0;
            } else {
                config.port = intFrom(rawPort, gateway, "port");
            }
            config.path = attrOr(gateway, "path", config.path);
            config.ioThreads = intAttr(gateway, "ioThreads", config.ioThreads);
        }

        Element login = child(root, "login", source);
        if (login != null) {
            String rawZone = attrOr(login, "zoneId", String.valueOf(config.zoneId));
            if (AUTO.equalsIgnoreCase(rawZone)) {
                config.zoneIdAuto = true;
                config.zoneId = 0;
            } else {
                config.zoneId = intFrom(rawZone, login, "zoneId");
            }
            config.accountPrefix = attrOr(login, "accountPrefix", config.accountPrefix);
            config.clientVersion = attrOr(login, "clientVersion", config.clientVersion);
            config.requestTimeout = Duration.ofMillis(intAttr(login, "timeoutMs", (int) config.requestTimeout.toMillis()));
            config.loginTimeout = Duration.ofMillis(intAttr(login, "loginTimeoutMs", (int) config.loginTimeout.toMillis()));
            config.maxConcurrentLogins = intAttr(login, "maxConcurrentLogins", config.maxConcurrentLogins);
            config.loginRetryCooldownMs = intAttr(login, "loginRetryCooldownMs", (int) config.loginRetryCooldownMs);
            config.accountCooldownMs = intAttr(login, "accountCooldownMs", (int) config.accountCooldownMs);
            String poolFile = attrOr(login, "accountPoolFile", "");
            if (!poolFile.isBlank()) {
                config.accountPoolFile = Path.of(poolFile.trim());
            }
        }

        Element run = child(root, "run", source);
        if (run != null) {
            config.players = intAttr(run, "players", config.players);
            config.script = attrOr(run, "script", config.script);
            config.duration = Duration.ofSeconds(intAttr(run, "durationSeconds", (int) config.duration.toSeconds()));
            config.iterationsPerPlayer = intAttr(run, "iterationsPerPlayer", config.iterationsPerPlayer);
            config.loginStaggerMs = intAttr(run, "loginStaggerMs", (int) config.loginStaggerMs);
            // 缺省 = auto（null），所以这里不能用 intAttr 的"缺省即回填"语义。
            String rampUpRaw = attrOr(run, "rampUpSeconds", "");
            if (!rampUpRaw.isBlank()) {
                config.rampUp = Duration.ofSeconds(Integer.parseInt(rampUpRaw.trim()));
            }
            config.thinkTimeMs = intAttr(run, "thinkTimeMs", (int) config.thinkTimeMs);
            config.burstPerRound = intAttr(run, "burstPerRound", config.burstPerRound);
            config.threads = intAttr(run, "threads", config.threads);
            config.reconnect = boolAttr(run, "reconnect", config.reconnect);
            config.maxReconnectAttempts = intAttr(run, "maxReconnectAttempts", config.maxReconnectAttempts);
        }

        Element results = child(root, "results", source);
        if (results != null) {
            config.resultsDirectory = Path.of(attrOr(results, "directory", config.resultsDirectory.toString()));
        }

        config.validate(source);
        return config;
    }

    /**
     * 越界的配置必须在<b>开跑之前</b>就报错。
     * <p>
     * 反例：{@code players="0"} 或 {@code durationSeconds="0"} 会让压测跑完立刻返回一个
     * "0 吞吐、0 失败"的漂亮报告 —— 这种假绿比失败危险得多。
     */
    private void validate(String source) {
        List<String> problems = new ArrayList<>();
        if (players < 1) {
            problems.add("players 必须 ≥ 1，实际 " + players);
        }
        if (duration.isZero() || duration.isNegative()) {
            problems.add("durationSeconds 必须 > 0，实际 " + duration.getSeconds());
        }
        if (iterationsPerPlayer < 0) {
            problems.add("iterationsPerPlayer 必须 ≥ 0（0 表示按 durationSeconds 跑满），实际 " + iterationsPerPlayer);
        }
        if (port < 1 || port > 65535) {
            if (!portAuto) {
                problems.add("port 必须在 1..65535，实际 " + port);
            }
        }
        if (loginStaggerMs < 0 || thinkTimeMs < 0) {
            problems.add("loginStaggerMs / thinkTimeMs 必须 ≥ 0");
        }
        if (rampUp != null && rampUp.isNegative()) {
            problems.add("rampUpSeconds 必须 ≥ 0（0 表示不分段），实际 " + rampUp.getSeconds());
        }
        if (burstPerRound < 0) {
            problems.add("burstPerRound 必须 ≥ 0（0 表示不补发轻请求），实际 " + burstPerRound);
        }
        if (burstPerRound > 0 && !SUPPORTS_BURST.contains(script)) {
            // 轻读 80_0 要求玩家<b>在队里</b>。sworn-write 的每一轮以"退队"收尾，
            // 退队之后再发 80_0 只会拿到 176005 USER_NOT_IN_TEAM —— 那会把每一轮都变成
            // 一次业务拒绝，报告上看像"脚本坏了"，而真实原因是这个开关用错了脚本。
            // 所以在这里就拦住，并把可用的脚本列出来。
            problems.add("burstPerRound 只支持读型脚本 " + SUPPORTS_BURST
                    + "（轻读 80_0 要求玩家在队里；sworn-write 每轮以退队收尾，"
                    + "退队后发 80_0 会回 176005），当前脚本是 " + script);
        }
        if (path == null || !path.startsWith("/")) {
            problems.add("path 必须以 / 开头，实际 " + path);
        }
        if (maxReconnectAttempts < 0) {
            problems.add("maxReconnectAttempts 必须 ≥ 0");
        }
        if (maxConcurrentLogins < 0) {
            problems.add("maxConcurrentLogins 必须 ≥ 0（0 表示不限），实际 " + maxConcurrentLogins);
        }
        if (loginRetryCooldownMs < 0) {
            problems.add("loginRetryCooldownMs 必须 ≥ 0，实际 " + loginRetryCooldownMs);
        }
        if (accountCooldownMs < 0) {
            problems.add("accountCooldownMs 必须 ≥ 0，实际 " + accountCooldownMs);
        }
        if (zoneId < 0) {
            problems.add("zoneId 不能为负，实际 " + zoneId);
        }
        // 脚本名要在这里就炸，而不是连了几百条连接之后。放进 problems 一起报，
        // 这样配置里有多处错误时能一次全看到，而不是改一处、再跑一次、再发现一处。
        // ⚠ 注册表为空（"可用: （空）"）不是"脚本名写错了"，而是
        // fleet.script.BuiltinScripts.install() 没被调用 —— 见那个类的注释。
        if (!Scripts.names().contains(script)) {
            problems.add("script 不存在: '" + script + "'，可用: " + String.join(", ", Scripts.names()));
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("配置 " + source + " 有 " + problems.size() + " 处问题:\n  - "
                    + String.join("\n  - ", problems));
        }
    }

    private static Element child(Element parent, String tag, String source) {
        Element found = null;
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element && tag.equals(((Element) node).getTagName())) {
                if (found != null) {
                    throw new IllegalStateException(source + " 里有多个 <" + tag + ">。"
                            + "多余的会被静默忽略，所以这里直接报错 —— 请合并成一个。");
                }
                found = (Element) node;
            }
        }
        return found;
    }

    private static String attrOr(Element element, String name, String fallback) {
        String value = element.getAttribute(name);
        return value == null || value.isEmpty() ? fallback : value.trim();
    }

    private static int intAttr(Element element, String name, int fallback) {
        String value = element.getAttribute(name);
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        return intFrom(value, element, name);
    }

    private static int intFrom(String value, Element element, String name) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("<" + element.getTagName() + "> 的 " + name
                    + " 不是整数（也不是 '" + AUTO + "'）: '" + value + "'");
        }
    }

    private static boolean boolAttr(Element element, String name, boolean fallback) {
        String value = element.getAttribute(name);
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
        if ("true".equals(normalized)) {
            return true;
        }
        if ("false".equals(normalized)) {
            return false;
        }
        throw new IllegalStateException("<" + element.getTagName() + "> 的 " + name
                + " 只能是 true/false，实际 '" + value + "'");
    }

    /**
     * 目标地址：{@code ws://host:port/path}（UDP 是 {@code udp://host:port}，<b>不带 path</b>）。
     * <p>
     * UDP 端点没有"路径"这个概念，所以这里不给它拼 {@code path}：拼上去只会让
     * {@code UdpTransport.open} 抛"UDP 端点没有路径"—— 那是给"手工传错地址"用的防线，
     * 不该被本方法自己踩中（{@code fleet.xml} 的 {@code path} 默认是 {@code /ws}，
     * 从 websocket 切到 udp 时它会留在配置里）。
     */
    public String targetUri() {
        String scheme = ("ws".equals(transport) || TRANSPORT_WEBSOCKET.equals(transport)) ? "ws" : transport;
        if (TRANSPORT_UDP.equals(scheme)) {
            return scheme + "://" + host + ":" + port;
        }
        return scheme + "://" + host + ":" + port + path;
    }

    // ---- 覆盖入口：命令行/场景 XML 会覆盖配置里的几项，避免为每次试跑改文件 ----

    public FleetConfig withPlayers(int value) {
        this.players = value;
        return this;
    }

    public FleetConfig withScript(String value) {
        this.script = value;
        return this;
    }

    public FleetConfig withDuration(Duration value) {
        this.duration = value;
        return this;
    }

    public FleetConfig withIterationsPerPlayer(int value) {
        this.iterationsPerPlayer = value;
        return this;
    }

    public FleetConfig withLoginStaggerMs(long value) {
        this.loginStaggerMs = value;
        return this;
    }

    /**
     * 设置爬坡段时长；{@code null} = 回到 auto（按错峰铺开时长推）。
     */
    public FleetConfig withRampUp(Duration value) {
        this.rampUp = value;
        return this;
    }

    /**
     * 设置单次请求的等待上限。
     * <p>
     * 用例需要它：验证"收尾等待不算进稳态窗口"时必须让玩家在窗口结束后<b>卡住</b>，
     * 而卡住多久由这个超时决定 —— 用默认的 10s 会让那条用例慢十倍。
     */
    public FleetConfig withRequestTimeout(Duration value) {
        this.requestTimeout = value;
        return this;
    }

    /**
     * 设置每轮末尾补发的轻请求条数（见 {@link #burstPerRound} 字段）。
     */
    public FleetConfig withBurstPerRound(int value) {
        this.burstPerRound = value;
        return this;
    }

    public FleetConfig withThinkTimeMs(long value) {
        this.thinkTimeMs = value;
        return this;
    }

    public FleetConfig withThreads(int value) {
        this.threads = value;
        return this;
    }

    public FleetConfig withAccountPrefix(String value) {
        this.accountPrefix = value;
        return this;
    }

    public FleetConfig withZoneId(int value) {
        this.zoneId = value;
        this.zoneIdAuto = false;
        return this;
    }

    /**
     * 让 zoneId 从 resource 库自动解析。
     */
    public FleetConfig withZoneAuto() {
        this.zoneId = 0;
        this.zoneIdAuto = true;
        return this;
    }

    public FleetConfig withResultsDirectory(Path value) {
        this.resultsDirectory = value;
        return this;
    }

    public FleetConfig withReconnect(boolean value) {
        this.reconnect = value;
        return this;
    }

    public FleetConfig withMaxReconnectAttempts(int value) {
        this.maxReconnectAttempts = value;
        return this;
    }

    /**
     * 登录并发上限（0 = 不限）。见 {@link #maxConcurrentLogins} 的说明。
     */
    public FleetConfig withMaxConcurrentLogins(int value) {
        this.maxConcurrentLogins = value;
        return this;
    }

    /**
     * 登录失败后重试同一账号前的最小间隔（防自我顶号）。
     */
    public FleetConfig withLoginRetryCooldownMs(long value) {
        this.loginRetryCooldownMs = value;
        return this;
    }

    /**
     * 用账号池（{@code null} = 关闭，沿用每轮新建账号名的老行为）。
     */
    public FleetConfig withAccountPoolFile(Path value) {
        this.accountPoolFile = value;
        return this;
    }

    /**
     * 账号归还后多久才可再次发放。
     */
    public FleetConfig withAccountCooldownMs(long value) {
        this.accountCooldownMs = value;
        return this;
    }

    public FleetConfig withTarget(String hostValue, int portValue, String pathValue) {
        this.host = hostValue;
        this.port = portValue;
        this.path = pathValue;
        this.portAuto = false;
        return this;
    }

    /**
     * 复制一份配置。
     * <p>
     * 逐档位扫描（{@code --sweep}）需要对同一份基线配置改出多个玩家数，
     * 直接改原对象会让"基线"被最后一次覆盖掉 —— 那样汇总表里每一档的配置都会写成同一个玩家数。
     */
    public FleetConfig copy() {
        FleetConfig c = new FleetConfig();
        c.name = name;
        c.transport = transport;
        c.host = host;
        c.port = port;
        c.path = path;
        c.ioThreads = ioThreads;
        c.portAuto = portAuto;
        c.zoneIdAuto = zoneIdAuto;
        c.zoneId = zoneId;
        c.accountPrefix = accountPrefix;
        c.clientVersion = clientVersion;
        c.requestTimeout = requestTimeout;
        c.loginTimeout = loginTimeout;
        c.players = players;
        c.script = script;
        c.duration = duration;
        c.iterationsPerPlayer = iterationsPerPlayer;
        c.loginStaggerMs = loginStaggerMs;
        c.rampUp = rampUp;
        c.thinkTimeMs = thinkTimeMs;
        c.burstPerRound = burstPerRound;
        c.threads = threads;
        c.reconnect = reconnect;
        c.maxReconnectAttempts = maxReconnectAttempts;
        c.maxConcurrentLogins = maxConcurrentLogins;
        c.loginRetryCooldownMs = loginRetryCooldownMs;
        c.accountPoolFile = accountPoolFile;
        c.accountCooldownMs = accountCooldownMs;
        c.resultsDirectory = resultsDirectory;
        return c;
    }

    // ---- 读取 ----

    public String name() {
        return name;
    }

    public String transport() {
        return transport;
    }

    /**
     * 是否让 loadDefault/load 之后由 {@link com.zyd.game.windowbench.cli.FleetMain} 从 msWorkspaceConfig.xml 推导 host。
     */
    public boolean isHostAuto() {
        return AUTO.equalsIgnoreCase(host);
    }

    /**
     * 是否让 {@link com.zyd.game.windowbench.cli.FleetMain} 从 msWorkspaceConfig.xml 的 TCPSeverPort 推导端口。
     */
    public boolean isPortAuto() {
        return portAuto;
    }

    /**
     * 是否让 {@link com.zyd.game.windowbench.cli.FleetMain} 从 resource 库的 ZoneConfig 解析 zoneId。
     */
    public boolean isZoneIdAuto() {
        return zoneIdAuto;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public String path() {
        return path;
    }

    public int ioThreads() {
        return ioThreads;
    }

    public int zoneId() {
        return zoneId;
    }

    public String accountPrefix() {
        return accountPrefix;
    }

    public String clientVersion() {
        return clientVersion;
    }

    public Duration requestTimeout() {
        return requestTimeout;
    }

    public Duration loginTimeout() {
        return loginTimeout;
    }

    public int players() {
        return players;
    }

    public String script() {
        return script;
    }

    public Duration duration() {
        return duration;
    }

    public int iterationsPerPlayer() {
        return iterationsPerPlayer;
    }

    public long loginStaggerMs() {
        return loginStaggerMs;
    }

    /**
     * 爬坡段时长（见 {@link #rampUp} 字段）。auto 时按 {@code loginStaggerMs × players} 推。
     * <p>
     * auto 之所以取"错峰铺开的理论时长"：那一刻是最后一个玩家<b>有机会开始登录</b>的时刻，
     * 也就是"启动段"在配置意义上的终点。它<b>不</b>保证所有人已经在线 ——
     * 实际登录耗时由服务端决定，所以报告里还要单独给"稳态起点在线数"。
     */
    public Duration rampUp() {
        if (rampUp != null) {
            return rampUp;
        }
        return Duration.ofMillis(loginStaggerMs * (long) players);
    }

    /**
     * 爬坡段是否是显式配的。
     * <p>
     * 报告要能区分"13s"是<b>人配的</b>还是<b>推出来的</b>：两者含义不同 ——
     * 推出来的值会随 {@code --players} 变，跨轮次比较时如果不标出来，
     * 会让人以为"窗口长度是自己控制的"。
     */
    public boolean isRampUpExplicit() {
        return rampUp != null;
    }

    public long thinkTimeMs() {
        return thinkTimeMs;
    }

    /**
     * 每轮末尾连续补发几条轻请求（见 {@link #burstPerRound} 字段）。0 = 不补。
     */
    public int burstPerRound() {
        return burstPerRound;
    }

    public int threads() {
        return threads;
    }

    public boolean reconnect() {
        return reconnect;
    }

    public int maxReconnectAttempts() {
        return maxReconnectAttempts;
    }

    /**
     * 登录并发上限；0 = 不限。见 {@link #maxConcurrentLogins}。
     */
    public int maxConcurrentLogins() {
        return maxConcurrentLogins;
    }

    /**
     * 登录失败后重试同一账号前的最小间隔（毫秒）。见 {@link #loginRetryCooldownMs}。
     */
    public long loginRetryCooldownMs() {
        return loginRetryCooldownMs;
    }

    /**
     * 账号池文件；{@code null} 表示不用池。见 {@link #accountPoolFile}。
     */
    public Path accountPoolFile() {
        return accountPoolFile;
    }

    /**
     * 账号归还后多久才可再次发放（毫秒）。见 {@link #accountCooldownMs}。
     */
    public long accountCooldownMs() {
        return accountCooldownMs;
    }

    /**
     * 是否启用账号池（{@link #accountPoolFile()} 非空）。
     */
    public boolean usesAccountPool() {
        return accountPoolFile != null;
    }

    public Path resultsDirectory() {
        return resultsDirectory;
    }

    /**
     * 账号名：<b>不用池时</b>的取名规则 {@code <前缀>-<运行戳>-<序号>}，固定宽度便于日志里对齐与排序。
     * <p>
     * 为什么带运行戳：账号一旦被创建（登录即建号），同一个名字<b>在服务端就是同一个玩家</b>。
     * 不带运行戳时，上一轮还没下线的会话会让这一轮的登录拿到 {@code 2006 被抢先登录}。
     * <p>
     * <b>这与账号池的方向正好相反，别把两者混在一起理解</b>：
     * 池化的账号（{@link AccountPool}）刻意<b>不</b>带运行戳，因为它们要跨轮次稳定复用；
     * 它不撞 {@code 2006} 靠的是另外两条规则 —— 同一账号同一时刻只发给一个玩家、
     * 归还后过冷却期再发。所以：
     * <ul>
     *   <li>不用池 → 每轮新号，靠"名字不同"避免顶号；</li>
     *   <li>用池 → 固定号复用，靠"不并发复用 + 冷却期"避免顶号。</li>
     * </ul>
     * 两条路线选一条，不要同时用（{@code PlayerFleet} 在池开启时不会调用本方法）。
     */
    public String accountOf(int index, String runTag) {
        return String.format(java.util.Locale.ROOT, "%s-%s-%06d", accountPrefix, runTag, index);
    }
}
