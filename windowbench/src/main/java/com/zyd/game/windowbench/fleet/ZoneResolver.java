package com.zyd.game.windowbench.fleet;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 按"主机:端口"解析出这台游戏服进程到底服务哪些 <b>zone</b>。
 * <p>
 * 为什么要固化这件事：zoneId 不能猜。服务端的映射关系是
 * {@code ZoneConfig.HostPort4MainServer} 里写的 {@code <ip>:<端口>}，
 * 一个进程可以同时服务多个 zone（本机就是 {@code 127.0.0.1:60201} → zone 18 + 19）。
 * 猜错 zoneId 的表现是"连上了、握手成功、然后登录被业务拒绝" ——
 * 和端口不通、和防火墙、和协议错误看起来都不一样，但特别容易被当成"服务器扛不住"。
 * 我第一版就是手工填了 1001，被服务端直接拒了。
 *
 * <h2>它查什么</h2>
 * {@code resource} 库（连接信息来自 {@link ServerWorkspace}）的 {@code ZoneConfig} 表：
 * <pre>
 * ZoneId | Name      | HostPort4MainServer  | MaxOnlineCount | IsUsing
 * 18     | zone-a   | 127.0.0.1:60201 | 1000           | 1
 * 19     | zone-b   | 127.0.0.1:60201 | 1000           | 1
 * </pre>
 *
 * <h2>{@code MaxOnlineCount} 是白拿的参照物</h2>
 * 它是<b>服务端自己声明</b>的在线上限。压测量出实测承载量之后，两者一比就能定性：
 * <ul>
 *   <li>实测 &lt; 配置上限 → 配置还没被压到，瓶颈在别处（或压测端先到顶了）；</li>
 *   <li>实测 ≈ 配置上限 → 说明压到了配置闸门，这时候调窗口没用，要调配置；</li>
 *   <li>实测 &gt; 配置上限 → 配置保守，可以考虑上调。</li>
 * </ul>
 * 没有这个数字，"实测 480"到底算好还是差是没法判断的。
 * <p>
 * 只读，不回写。压测端不应该有能力改生产配置。
 */
public final class ZoneResolver {

    /**
     * 一个 zone 的关键信息。
     *
     * @param zoneId       服编号（<b>不是</b>服外显编号）——登录请求要填的就是它
     * @param name         服名
     * @param zoneDisplayId 服外显编号
     * @param maxOnlineCount 服务端声明的在线上限（承载量参照物）
     * @param using        是否启用
     * @param hostPort4MainServer 该 zone 挂在哪台 mainserver 上
     */
    public record Zone(int zoneId, String name, int zoneDisplayId, int zoneResourceId,
                       boolean using, int maxOnlineCount, String hostPort4MainServer) {

        public String describe() {
            return String.format(Locale.ROOT, "zone %d (%s)%s  maxOnline=%d  挂载于 %s",
                    zoneId, name, using ? "" : " [未启用]", maxOnlineCount,
                    hostPort4MainServer == null || hostPort4MainServer.isBlank()
                            ? "(空)" : hostPort4MainServer);
        }
    }

    /**
     * 匹配规则的说明（要写进报告：结论依赖哪条规则，人才能判断它可不可信）。
     */
    public enum MatchRule {
        /** 完整 {@code host:port} 匹配 —— 最可信。 */
        HOST_AND_PORT,
        /** 只匹配主机名 —— 端口可能对外映射过，可信度次之。 */
        HOST_ONLY,
        /** 主机名与配置里的 Host 不同，但能对上本机某个网卡地址。 */
        LOCAL_ADDRESS,
        /** 没匹配到任何 zone。 */
        NONE
    }

    /**
     * 解析结果。
     */
    public record Resolution(MatchRule rule, List<Zone> zones, List<String> tried,
                             List<String> databaseSample) {

        public boolean found() {
            return !zones.isEmpty();
        }

        /**
         * 当有多个 zone 挂在同一个 host:port 时用哪个。
         * <p>
         * 取<b>最小</b>的 ZoneId，并让调用方把全部候选都打印出来 ——
         * 静默挑一个是最糟的做法（压出来的数字属于哪个服都说不清）。
         * 想压特定的那个就用 {@code --zone=<id>} 显式指定。
         */
        public Zone preferred() {
            return zones.stream().min(java.util.Comparator.comparingInt(Zone::zoneId)).orElse(null);
        }

        public String describe() {
            StringBuilder sb = new StringBuilder();
            sb.append("匹配规则 : ").append(rule).append('\n');
            sb.append("候选 zone: ").append(zones.isEmpty() ? "(无)" : "").append('\n');
            for (Zone zone : zones) {
                sb.append("  - ").append(zone.describe()).append('\n');
            }
            if (!tried.isEmpty()) {
                sb.append("尝试过   : ").append(String.join(" / ", tried)).append('\n');
            }
            if (!databaseSample.isEmpty()) {
                sb.append("库里的样本: ").append(String.join(", ", databaseSample)).append('\n');
            }
            return sb.toString();
        }
    }

    private ZoneResolver() {
    }

    /**
     * 按 {@code host:port} 解析。
     *
     * @param workspace 提供 resource 库连接信息
     * @param hostPort  形如 {@code 127.0.0.1:60201}
     * @throws IllegalStateException 数据库不可用/查不动（错误里带上"下一步该做什么"）
     */
    public static Resolution resolve(ServerWorkspace workspace, String hostPort) {
        List<Zone> all = findAll(workspace);
        return match(all, hostPort, localAddresses());
    }

    /**
     * 全部 zone（不分主机）。给 {@code --list-zones} 用。
     */
    public static List<Zone> findAll(ServerWorkspace workspace) {
        if (!workspace.hasDatabase()) {
            throw new IllegalStateException("msWorkspaceConfig.xml 里没有可用的 resource 库连接信息"
                    + "（需要 Resource_URL / Resource_User / Resource_Password）: " + workspace.file());
        }
        String password = workspace.dbPassword();
        if (password == null) {
            throw new IllegalStateException("resource 库密码为空或解密失败；检查 "
                    + workspace.file() + " 的 Resource_Password / Resource_CipherPwd");
        }
        String sql = "SELECT ZoneId, Name, ZoneDisplayId, ZoneResourceId, IsUsing, MaxOnlineCount, "
                + "HostPort4MainServer FROM ZoneConfig";
        requireDriver(workspace.jdbcUrl());
        try (Connection connection = DriverManager.getConnection(
                workspace.jdbcUrl(), workspace.dbUser(), password);
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            List<Zone> zones = new ArrayList<>();
            while (rs.next()) {
                zones.add(new Zone(
                        rs.getInt("ZoneId"),
                        rs.getString("Name"),
                        rs.getInt("ZoneDisplayId"),
                        rs.getInt("ZoneResourceId"),
                        rs.getInt("IsUsing") > 0,
                        rs.getInt("MaxOnlineCount"),
                        rs.getString("HostPort4MainServer")));
            }
            return zones;
        } catch (SQLException e) {
            throw new IllegalStateException("查询 resource 库的 ZoneConfig 失败（"
                    + workspace.dbHost() + ":" + workspace.dbPort() + "/" + workspace.dbName() + " 用户 "
                    + workspace.dbUser() + "）: " + e.getMessage()
                    + "\n  可能原因：库在别的网段/需要 VPN、密码已轮换、或 ZoneConfig 表不在这个库里。"
                    + "\n  绕开办法：显式指定 --zone=<id> 跳过自动解析。", e);
        }
    }

    /**
     * 确认 classpath 上有能处理这个 URL 的 JDBC 驱动。
     *
     * <h2>为什么单独查一次，而不是让 {@code DriverManager} 自己报错</h2>
     * 没有驱动时 {@code DriverManager.getConnection} 抛的是
     * {@code SQLException: No suitable driver found for jdbc:mysql://...}，
     * 会被下面那个 catch 包成"库在别的网段 / 需要 VPN / 密码已轮换"——
     * <b>把"少了一个 jar"说成"网络或密码问题"</b>，而这两件事的处置完全不同。
     * 所以这里先判一次，失败信息直接指向"把驱动 jar 放进来"。
     *
     * <h2>为什么本工具不打包驱动（这是许可问题，不是体积问题）</h2>
     * MySQL Connector/J 是 <b>GPL-2.0 + FOSS 例外</b>。把它打进本工具的发行包，
     * 等于让每个拿到发行包的人都承担一次 GPL 再分发义务；而本工程的整体许可是
     * AGPL-3.0（见 platform/LICENSE 与 COMMERCIAL-LICENSE.md 的决策记录）。所以驱动<b>由使用方自备</b> ——
     * 这与本工程对 SLF4J 绑定的做法一致（{@code engine} 只依赖 slf4j-api，
     * 绑定由运行方提供）。需要本机跑通时用 Maven profile {@code mysql-driver}，
     * 或手工把驱动 jar 放进发行包的 lib/。
     */
    private static void requireDriver(String jdbcUrl) {
        try {
            DriverManager.getDriver(jdbcUrl);
        } catch (SQLException e) {
            throw new IllegalStateException("classpath 上没有能处理该 URL 的 JDBC 驱动：" + jdbcUrl
                    + "\n  本工具**不打包**数据库驱动（MySQL Connector/J 是 GPL-2.0 + FOSS 例外，"
                    + "随发行包分发会带来再分发义务），请自备："
                    + "\n    1) 本机/IDE：mvn -Pmysql-driver ...（见 windowbench/pom.xml 的 profile 注释），"
                    + "或把 mysql-connector-j-*.jar 加进 -cp；"
                    + "\n    2) 发行包：把驱动 jar 放进 <发行根>/lib/（启动脚本已把它整体加进 classpath）；"
                    + "\n  绕开办法：显式指定 --zone=<id> 跳过自动解析。", e);
        }
    }

    /**
     * 纯匹配逻辑（不碰数据库）—— 单独拆出来是为了能脱离数据库做回归。
     */
    static Resolution match(List<Zone> all, String hostPort, Set<String> localAddresses) {
        List<String> tried = new ArrayList<>();
        tried.add("host:port=" + hostPort);

        // 规则 1：完整 host:port 命中 HostPort4MainServer 里的某一项（该列是逗号分隔的列表）
        List<Zone> exact = new ArrayList<>();
        for (Zone zone : all) {
            for (String entry : entries(zone)) {
                if (entry.equalsIgnoreCase(hostPort)) {
                    exact.add(zone);
                    break;
                }
            }
        }
        if (!exact.isEmpty()) {
            return new Resolution(MatchRule.HOST_AND_PORT, exact, tried, sample(all));
        }

        String host = hostOf(hostPort);
        tried.add("host=" + host);

        // 规则 2：只比主机名（端口可能对外做过映射；同机多进程时尤其常见）
        List<Zone> byHost = new ArrayList<>();
        for (Zone zone : all) {
            for (String entry : entries(zone)) {
                if (hostOf(entry).equalsIgnoreCase(host)) {
                    byHost.add(zone);
                    break;
                }
            }
        }
        if (!byHost.isEmpty()) {
            return new Resolution(MatchRule.HOST_ONLY, byHost, tried, sample(all));
        }

        // 规则 3：拿本机网卡地址去对（配置里写的是 DNS 名或过时 IP 时兜底）
        tried.add("本机地址=" + String.join(",", localAddresses));
        List<Zone> byLocal = new ArrayList<>();
        for (Zone zone : all) {
            for (String entry : entries(zone)) {
                if (localAddresses.contains(hostOf(entry))) {
                    byLocal.add(zone);
                    break;
                }
            }
        }
        if (!byLocal.isEmpty()) {
            return new Resolution(MatchRule.LOCAL_ADDRESS, byLocal, tried, sample(all));
        }

        return new Resolution(MatchRule.NONE, List.of(), tried, sample(all));
    }

    /**
     * 本机全部 IPv4 地址（用于规则 3 的兜底匹配）。
     */
    static Set<String> localAddresses() {
        Set<String> addresses = new LinkedHashSet<>();
        try {
            for (java.net.NetworkInterface nic : java.util.Collections.list(
                    java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp()) {
                    continue;
                }
                for (java.net.InterfaceAddress address : nic.getInterfaceAddresses()) {
                    if (address.getAddress() instanceof java.net.Inet4Address) {
                        addresses.add(address.getAddress().getHostAddress());
                    }
                }
            }
        } catch (java.net.SocketException e) {
            // 拿不到网卡信息不影响规则 1/2；没有它就少一个兜底而已。
        }
        return addresses;
    }

    /**
     * {@code HostPort4MainServer} 是逗号分隔的列表，逐项拆分。
     */
    private static List<String> entries(Zone zone) {
        List<String> out = new ArrayList<>();
        String raw = zone.hostPort4MainServer();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static String hostOf(String hostPort) {
        String value = hostPort == null ? "" : hostPort.trim();
        int colon = value.lastIndexOf(':');
        return colon < 0 ? value : value.substring(0, colon);
    }

    /**
     * 库里的前几条样本：匹配失败时让人一眼看出"库里到底长什么样"，
     * 而不是只被告知"没找到"。
     */
    private static List<String> sample(List<Zone> all) {
        List<String> out = new ArrayList<>();
        int count = 0;
        for (Zone zone : all) {
            if (zone.hostPort4MainServer() != null && !zone.hostPort4MainServer().isBlank()) {
                out.add(zone.zoneId() + "→" + zone.hostPort4MainServer());
                if (++count >= 8) {
                    break;
                }
            }
        }
        return out;
    }
}
