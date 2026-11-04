package com.zyd.game.windowbench.fleet;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import com.zyd.game.windowbench.ArtifactLocator;
import com.zyd.game.windowbench.DistributionLayout;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 游戏服工作区配置（{@code msWorkspaceConfig.xml}）的读取。
 * <p>
 * 存在的理由：这份文件是"这个进程到底在服务谁"的<b>唯一权威来源</b> ——
 * 监听端口、绑定的 Host、以及 resource 库的连接信息都在里面。压测端每次都手工抄一遍
 * 端口和 zoneId，抄错的表现是"连上了但登录被拒"或"连到了别的服"，而且没有任何提示。
 * 所以这里读它，并把读到的值打印出来让人核对。
 *
 * <h2>为什么用文件路径而不是从进程探测</h2>
 * 探测（扫监听端口、读进程命令行）看起来更"自动"，但它在多实例、容器、以及在别的机器上
 * 跑压测端时全部失效，而且猜错时没有任何提示。显式读一份被版本管理的配置文件，
 * 结果可复现、可核对、可指向别的环境。
 *
 * <h2>定位顺序</h2>
 * <ol>
 *   <li>系统属性 {@code windowbench.workspace.config}；</li>
 *   <li><b>发行包布局</b>：{@code <发行根>/config/msWorkspaceConfig.xml}
 *       （见 {@link DistributionLayout}）—— 发行包里<b>不预置</b>这份文件，
 *       因为里面有数据库连接（含密码）；需要 {@code --zone=auto} 的人自己拷进来；</li>
 *   <li>从当前目录逐级向上找任一模块下的
 *       {@code src/main/config/msWorkspaceConfig.xml}（见 {@link ArtifactLocator}；
 *       不写死模块名，因为产出它的工程可能改名或搬家）。</li>
 * </ol>
 */
public final class ServerWorkspace {

    public static final String PROP_CONFIG = "windowbench.workspace.config";

    /**
     * 发行包内的相对路径（放在 {@code config/} 下，使用者自备）。
     */
    public static final String DISTRIBUTION_RELATIVE = DistributionLayout.CONFIG_DIR + "/msWorkspaceConfig.xml";

    /** 相对「某个模块根」的配置路径（模块根由 {@link ArtifactLocator} 在向上查找时确定）。 */
    private static final String CANDIDATE = "src/main/config/msWorkspaceConfig.xml";

    private final Path file;
    private final String host;
    private final int port;
    private final String jdbcUrl;
    private final String user;
    private final String rawPassword;
    private final boolean cipherPwd;

    private ServerWorkspace(Path file, String host, int port, String jdbcUrl, String user,
                            String rawPassword, boolean cipherPwd) {
        this.file = file;
        this.host = host;
        this.port = port;
        this.jdbcUrl = jdbcUrl;
        this.user = user;
        this.rawPassword = rawPassword;
        this.cipherPwd = cipherPwd;
    }

    /**
     * 用约定路径加载。找不到就明确报错（而不是让上层拿到一堆 null）。
     */
    public static ServerWorkspace loadDefault() {
        String override = System.getProperty(PROP_CONFIG);
        if (override != null && !override.isEmpty()) {
            return load(Paths.get(override));
        }
        Path fromDistribution = DistributionLayout.find(DISTRIBUTION_RELATIVE);
        if (fromDistribution != null) {
            return load(fromDistribution);
        }
        Path found = ArtifactLocator.searchUpwards(CANDIDATE);
        if (found == null) {
            throw new IllegalStateException("找不到 msWorkspaceConfig.xml；从 "
                    + Paths.get("").toAbsolutePath() + " 向上没有找到任一模块下的 " + CANDIDATE
                    + "，发行包里的 " + DISTRIBUTION_RELATIVE + " 也不存在（发行根="
                    + DistributionLayout.root() + "）。"
                    + "用 -D" + PROP_CONFIG + "=<文件> 指定，或把它拷到发行包的 "
                    + DistributionLayout.CONFIG_DIR + "/ 下，或显式给出 --host/--port/--zone。");
        }
        return load(found);
    }

    public static ServerWorkspace load(Path file) {
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("msWorkspaceConfig.xml 不存在: " + file.toAbsolutePath());
        }
        try (InputStream in = Files.newInputStream(file)) {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            Element root = builder.parse(in).getDocumentElement();
            Element batch = firstChild(root, "KeyValueBatch");
            if (batch == null) {
                throw new IllegalStateException(file + " 里没有 <KeyValueBatch>");
            }
            String host = text(batch, "Host");
            int port = parseInt(text(batch, "TCPSeverPort"), "TCPSeverPort", file);
            if (host == null || host.isBlank()) {
                throw new IllegalStateException(file + " 里没有 <Host>（它是这个进程绑定的对外地址）");
            }
            return new ServerWorkspace(file, host.trim(), port,
                    text(batch, "Resource_URL"),
                    text(batch, "Resource_User"),
                    text(batch, "Resource_Password"),
                    "true".equalsIgnoreCase(trimToNull(text(batch, "Resource_CipherPwd"))));
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("解析 " + file + " 失败: " + e.getMessage(), e);
        }
    }

    /**
     * 配置文件的绝对路径（写进报告，让人知道用的是哪份）。
     */
    public Path file() {
        return file;
    }

    /**
     * 这个进程绑定的对外地址（与 {@link #port()} 一起就是它在 resource 库里的身份）。
     */
    public String host() {
        return host;
    }

    /**
     * 业务网关端口（{@code TCPSeverPort}）。
     * <p>
     * 注意不要和同一个文件里的 {@code RMIPort} 搞混 —— RMI 端口也能建 TCP 连接，
     * 连错了的表现是"握手直接断"，和"端口不通"看起来很像，很容易查错方向。
     */
    public int port() {
        return port;
    }

    /**
     * {@code Host:Port}，即 resource 库 {@code ZoneConfig.HostPort4MainServer} 里的写法。
     */
    public String hostPort() {
        return host + ":" + port;
    }

    /**
     * 目标地址：{@code ws://Host:Port/ws}（gameclient 用的就是 {@code /ws}）。
     */
    public String webSocketUri() {
        return "ws://" + host + ":" + port + "/ws";
    }

    public String jdbcUrl() {
        return jdbcUrl;
    }

    public String dbUser() {
        return user;
    }

    /**
     * 数据库密码（<b>已解密</b>）。
     * <p>
     * 配置文件里存的是密文（{@code Resource_CipherPwd=true}），由
     * {@link WorkspacePasswordCipher} 解 —— 它是服务端那套
     * {@code PwdCryptHelper} 的逐字节兼容移植（原实现所在的
     * {@code 旧构件 dbconnector} 没有声明许可证，已删除；
     * 兼容性由固定向量用例守着）。
     * <p>
     * <b>失败时不返回 {@code null}</b>：解不出来就抛 {@link IllegalStateException}。
     * 返回 {@code null} 会让调用方（{@code ZoneResolver}）把"密文坏了"和"根本没配密码"
     * 混成同一条提示，而这两件事的处置完全不同 —— 前者要去改配置文件里的口令，后者要去补配置。
     */
    public String dbPassword() {
        if (rawPassword == null) {
            return null;
        }
        if (!cipherPwd) {
            return rawPassword;
        }
        return WorkspacePasswordCipher.decrypt(rawPassword);
    }

    /**
     * 是否配了可用的数据库连接（缺任一项就没法查 zone）。
     */
    public boolean hasDatabase() {
        return jdbcUrl != null && !jdbcUrl.isBlank() && user != null && !user.isBlank();
    }

    /**
     * 从 JDBC URL 里取主机名（{@code jdbc:mysql://<db-host>:3306/resource} → {@code <db-host>}）。
     */
    public String dbHost() {
        String endpoint = jdbcEndpoint();
        int colon = endpoint.lastIndexOf(':');
        return colon < 0 ? endpoint : endpoint.substring(0, colon);
    }

    /**
     * 从 JDBC URL 里取端口；没写端口时按 MySQL 默认 3306。
     */
    public int dbPort() {
        String endpoint = jdbcEndpoint();
        int colon = endpoint.lastIndexOf(':');
        if (colon < 0) {
            return 3306;
        }
        try {
            return Integer.parseInt(endpoint.substring(colon + 1));
        } catch (NumberFormatException e) {
            return 3306;
        }
    }

    /**
     * 从 JDBC URL 里取库名。
     */
    public String dbName() {
        String url = jdbcUrl == null ? "" : jdbcUrl;
        int slash = url.indexOf('/', url.indexOf("//") + 2);
        if (slash < 0) {
            return null;
        }
        String rest = url.substring(slash + 1);
        int question = rest.indexOf('?');
        return question < 0 ? rest : rest.substring(0, question);
    }

    /**
     * JDBC URL 里的 {@code host:port} 部分。
     */
    private String jdbcEndpoint() {
        String url = jdbcUrl == null ? "" : jdbcUrl;
        int marker = url.indexOf("//");
        if (marker < 0) {
            throw new IllegalStateException("Resource_URL 格式不认识（期望 jdbc:mysql://host:port/db）: " + jdbcUrl);
        }
        String rest = url.substring(marker + 2);
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }

    @Override
    public String toString() {
        return "ServerWorkspace[" + hostPort() + " from " + file + "]";
    }

    // ---- 解析辅助 ----

    private static Element firstChild(Element parent, String tag) {
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element && tag.equals(((Element) node).getTagName())) {
                return (Element) node;
            }
        }
        return null;
    }

    private static String text(Element parent, String tag) {
        Element child = firstChild(parent, tag);
        return child == null ? null : child.getTextContent();
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static int parseInt(String value, String field, Path file) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(file + " 里没有 <" + field + ">");
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(file + " 里的 <" + field + "> 不是整数: '" + value + "'");
        }
    }
}
