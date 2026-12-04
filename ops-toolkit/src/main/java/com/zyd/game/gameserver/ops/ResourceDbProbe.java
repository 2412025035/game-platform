package com.zyd.game.gameserver.ops;

import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.ResourceDbConfigLoader;
import com.zyd.game.gameserver.db.crypto.PwdCrypt;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.db.runtime.JdbcDb;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneLoader;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.gameserver.redis.RedisConfigLoader;
import com.zyd.game.redis.RedisNodeSpec;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 资源库连通性探针：用<b>外部提供的 workspace 配置</b>连一次资源库，打印版本号。
 *
 * <p><b>定位</b>：手工工具，不是测试、也不是启动入口。用途是回答一个问题 ——
 * 「这份 workspace 配置里的 {@code Resource_*} 还能不能连上」，从而把「连不上库」
 * 与「配置/代码问题」区分开。T02 第二段（隔离依赖的集成验证）从这里起步。
 *
 * <p><b>为什么不在用例里</b>：它需要真实库与真实口令，放进 {@code src/test} 会让
 * 没有库的环境整批失败，也等于把「必须有外部服务」写进构建。手工跑、结果落盘。
 *
 * <p><b>安全约束（改这个类之前必读）</b>：
 * <ul>
 *   <li>配置路径由命令行给出，<b>不内置任何主机、账号、口令</b>；</li>
 *   <li>只执行只读语句（默认 {@code SELECT VERSION()}），不写库、不读业务表；</li>
 *   <li>输出里<b>不打印口令</b>，也不打印查询到的业务数据（只打版本号或计数）；</li>
 *   <li>{@code Resource_CipherPwd=true} 时由 {@code PwdCrypt} 解密，本类不打印密文也不打印明文。</li>
 * </ul>
 *
 * <p><b>用法</b>（在 {@code platform} 目录，classpath 见 {@code target/cp.txt}）：
 * <pre>
 *   java -cp "mainserver\target\classes;$(cat mainserver\target\cp.txt)" \
 *        com.zyd.game.gameserver.ops.ResourceDbProbe \
 *        --workspace-config=&lt;配置目录&gt;\msWorkspaceConfig.xml
 * </pre>
 *
 * <p>退出码：0 = 连上并查到了版本号；2 = 参数错误；1 = 连接/查询失败（异常栈打 stderr）。
 */
public final class ResourceDbProbe {

    private ResourceDbProbe() {
    }

    public static void main(String[] args) {
        String workspaceConfig = null;
        boolean loadZones = false;
        boolean loadResources = false;
        boolean loadRedis = false;
        for (String arg : args) {
            if (arg.startsWith("--workspace-config=")) {
                workspaceConfig = arg.substring("--workspace-config=".length());
            } else if ("--zones".equals(arg)) {
                loadZones = true;
            } else if ("--resources".equals(arg)) {
                loadZones = true;
                loadResources = true;
            } else if ("--redis".equals(arg)) {
                loadRedis = true;
            } else {
                System.err.println("用法：ResourceDbProbe [--workspace-config=<msWorkspaceConfig.xml 的路径>]"
                        + " [--zones] [--resources] [--redis]");
                System.err.println("  （不写 --workspace-config 时读工作目录 ops.properties 的 configDir/workspaceConfig）");
                System.exit(2);
            }
        }
        if (workspaceConfig == null) {
            Path fallback = OpsEnv.workspaceConfig();
            if (fallback != null) {
                workspaceConfig = fallback.toString();
            }
        }
        if (workspaceConfig == null) {
            System.err.println(OpsEnv.hint("workspaceConfig", "--workspace-config"));
            System.exit(2);
        }
        try {
            Path path = Paths.get(workspaceConfig).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path)) {
                System.err.println("找不到配置文件：" + path);
                System.exit(2);
            }
            String xml = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
            String scopes = value(xml, "Resource_AppScopes");
            String url = value(xml, "Resource_URL");
            String user = value(xml, "Resource_User");
            String password = value(xml, "Resource_Password");
            // 缺省 false：与引擎的约定一致（「不写 = 不加密」）。早先这里写死 true，
            // 于是「本地明文口令」的配置一律在解密阶段报
            // `<CryptPwdHelper> decrypt password error!`，看起来像口令错。
            boolean cipherPwd = Boolean.parseBoolean(value(xml, "Resource_CipherPwd"));
            if (cipherPwd) {
                password = PwdCrypt.decrypt(password);
            }
            // 只打「连哪里、用哪个账号」，不打口令。
            System.out.println("config=" + path);
            System.out.println("url=" + url);
            System.out.println("user=" + user);
            System.out.println("cipherPwd=" + cipherPwd);
            String[] appScopes = scopes == null ? new String[0] : scopes.split("/");
            DriverManagerDataSource dataSource = new DriverManagerDataSource(url, user, password);
            Jdbc jdbc = new Jdbc(dataSource);
            Object version = jdbc.queryOne("SELECT VERSION()", rs -> rs.getObject(1)).orElse(null);
            System.out.println("DB_OK version=" + version);
            if (loadZones) {
                // 只打印区服标识与资源归属，不读用户数据。
                // 顺序照 DbConfigInitial：先按配置树建池（资源库里的库组/连接池定义），再读区服。
                // ZoneLoader 的两参构造用调用方给的 Db，不经过任何静态单例。
                List<DbGroupSpec> groups = ResourceDbConfigLoader.load(jdbc, appScopes);
                DbManager.getInstance().init(groups);
                try {
                    JdbcDb resourceDb = new JdbcDb("resource", dataSource);
                    ZoneLoader loader = new ZoneLoader(resourceDb, resourceDb);
                    List<ZoneConfig> zones = loader.loadZoneConfigList();
                    System.out.println("ZONES count=" + zones.size());
                    for (ZoneConfig zone : zones) {
                        System.out.println("  zoneId=" + zone.getZoneId()
                                + " name=" + zone.getName()
                                + " resourceId=" + zone.getZoneResourceId()
                                + " using=" + zone.isUsing()
                                + " atRunTime=" + zone.isAtRunTime());
                    }
                    if (loadResources) {
                        printResources(zones);
                    }
                } finally {
                    DbManager.getInstance().destroy();
                }
            }
            if (loadRedis) {
                printRedisEndpoints(jdbc, appScopes);
            }
        } catch (Throwable t) {
            System.err.println("DB_FAIL " + t);
            t.printStackTrace();
            System.exit(1);
        }
    }

    /**
     * 打印 Redis 端点并逐个做 TCP 连通性探测。
     *
     * <p>节点定义来自资源库（{@link RedisConfigLoader} 读 {@code RedisSource} + {@code redisresourceconf}），
     * 所以这里<b>不需要</b>初始化 {@code RedisManager}，也就不会建连接池。
     *
     * <p>只打印节点名与 host:port（配置里没有口令字段）；探测只做 TCP 连接与一次 {@code PING}。
     */
    private static void printRedisEndpoints(Jdbc jdbc, String[] appScopes) {
        List<RedisNodeSpec> nodes = RedisConfigLoader.load(jdbc, appScopes);
        System.out.println("REDIS nodes=" + nodes.size());
        for (RedisNodeSpec node : nodes) {
            System.out.println("  node=" + node.name()
                    + " endpoint=" + node.host() + ":" + node.port()
                    + " reachable=" + isTcpReachable(node.host(), node.port())
                    + " ping=" + ping(node.host(), node.port()));
        }
    }

    /** 1 秒超时的 TCP 连通性探测（不建连成功后不发任何协议数据）。 */
    private static boolean isTcpReachable(String host, int port) {
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), 1000);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 发一次 {@code PING}，验证「能连上」之外还能真的对话（含口令校验）。
     *
     * <p>只打结果（PONG / 异常类型），不打口令、不打返回内容里的任何业务键。
     */
    private static String ping(String host, int port) {
        try (redis.clients.jedis.Jedis jedis = new redis.clients.jedis.Jedis(host, port)) {
            return jedis.ping();
        } catch (Throwable t) {
            return "FAIL(" + t.getClass().getSimpleName() + ")";
        }
    }

    /**
     * 打印「区服资源」层面的归属信息：库名、Redis 节点名、用户库组是否存在、战区 tag 数。
     *
     * <p>只打标识与计数：不打印连接串、不打印账号、不读任何业务表。
     * 目的是回答「下一步该连哪个库/哪个 Redis」以及「Redis 到底配了几个节点」。
     */
    private static void printResources(List<ZoneConfig> zones) {
        Map<Integer, com.zyd.game.gameserver.zone.config.ZoneResourceConfig> byResourceId = new LinkedHashMap<Integer, com.zyd.game.gameserver.zone.config.ZoneResourceConfig>();
        for (ZoneConfig zone : zones) {
            com.zyd.game.gameserver.zone.config.ZoneResourceConfig config = zone.getResourceConfig();
            if (config != null) {
                byResourceId.putIfAbsent(config.getZoneResourceId(), config);
            }
        }
        System.out.println("RESOURCES count=" + byResourceId.size());
        for (Map.Entry<Integer, com.zyd.game.gameserver.zone.config.ZoneResourceConfig> entry : byResourceId.entrySet()) {
            com.zyd.game.gameserver.zone.config.ZoneResourceConfig config = entry.getValue();
            List<String> redisNodes = config.getRedisNodeNameList();
            System.out.println("  resourceId=" + config.getZoneResourceId()
                    + " zoneDb=" + config.getZoneDbName()
                    + " redisNodes=" + (redisNodes == null ? "none" : redisNodes.size() + "" + redisNodes)
                    + " nodeId=" + config.getNodeId());
        }
    }

    /** 从 {@code msWorkspaceConfig.xml} 的 KeyValueBatch 里取一个键；缺失时返回 {@code null}。 */
    private static String value(String xml, String key) {
        Matcher matcher = Pattern.compile("<" + key + ">(.*?)</" + key + ">", Pattern.DOTALL).matcher(xml);
        return matcher.find() ? matcher.group(1).trim() : null;
    }
}
