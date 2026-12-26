package com.zyd.game.gameserver;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.gameserver.config.AppConfig;
import com.zyd.game.gameserver.config.tables.ConfigSnapshotSources;
import com.zyd.game.gameserver.config.tables.ConfigTablesInitial;
import com.zyd.game.gameserver.db.crypto.PwdCrypt;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.monitor.MetricsConfig;
import com.zyd.game.gameserver.monitor.MetricsRuntime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 进程入口：启动整套服务（<b>只有一个引擎</b>，{@code game-platform/engine} 的 {@link GameServerEngine}）。
 *
 * <p><b>没有「选引擎」这回事</b>：入口只起自有引擎，命令行参数全部忽略
 * （部署脚本可能还带着历史参数，忽略它们与「无参数也能起」等价）。
 *
 * <p><b>回滚 = 用旧部署</b>（上一个版本的产物 + 它的启动脚本），不是加参数。
 * 见 {@code docs/own-engine-deployment.md} §6。
 *
 * <p><b>配置是两套文件</b>（这是最容易漏的地方）：引擎配置在 5 个 yaml
 * （{@code engine/observer/transport/handler/extension}.yaml，由 {@code -Dcom.zyd.game.engine.configPath}
 * 指向）；<b>业务配置仍是那两份 XML</b>（{@code AppConfig} 读 {@code msConfig.xml} +
 * {@code msWorkspaceConfig.xml}）。缺任何一套都起不来。
 *
 * <p><b>默认配置在模块自己的 resources 里</b>（2026-12-03 起）：两套文件都放在
 * {@code src/main/resources/mainserver-config/}，所以 IDE 里<b>零参数</b>就能起。
 * 显式 {@code -D} 仍然优先 —— 部署方指向外部目录/文件时行为不变。
 * 这里只补「没配时才用」的默认值，不覆盖任何已设置的属性。
 *
 * <p><b>proto 路径</b>：引擎的 CmdPb 处理器需要 {@code protoDescSetPath} / {@code protoMappingPath}。
 * 未显式 {@code -D} 时，从 {@code msConfig.xml} 的 {@code ProtoDescSetPath} / {@code ProtoMappingPath}
 * 读取；相对路径按仓库根解析（从 {@code user.dir} 往上找 {@code game-platform/mainserver/pom.xml}），
 * 这样从 IDE 的模块目录或仓库根启动都能指向同一份 {@code game-platform/proto}。
 *
 * <p><b>启动前先查 {@code engine.yaml} 在不在</b>：缺了它引擎会退到默认目录 {@code ./config/}
 * 继续跑，然后在更深处以「端口」相关的报错失败（见 {@code docs/own-engine-deployment.md} §4）。
 * 这条前置检查把「少配了哪个文件、去哪看清单、怎么回滚」直接写进失败信息。
 *
 * <p><b>关闭</b>：挂 JVM 关闭钩子（Ctrl-C / SIGTERM 走受控关闭）；此外引擎支持管理命令
 * {@code shutdown}（{@code AdminMessageHandler} 直接处理）。
 *
 * <p><b>并发</b>：{@link #launch} 只应在进程启动时调用一次。引擎有「同 JVM 只能启动一次」的硬约束
 * （{@code TCPNettyEngine} 的 {@code AttributeKey} 名字全局唯一），重复调用会抛 —— 这是刻意的响亮失败。
 */
public final class ServerLauncher {

    /**
     * 模块自带配置的类路径目录：{@code src/main/resources/mainserver-config/}。
     *
     * <p>两套配置（引擎 5 个 yaml + 业务 2 个 XML）都放这里，IDE 里零参数启动即可读到；
     * 部署方仍可用 {@code -D} 指向外部目录覆盖。
     */
    static final String BUNDLED_CONFIG_DIR = "classpath:mainserver-config/";

    /**
     * 自有引擎配置目录的默认值：与 {@link #BUNDLED_CONFIG_DIR} 相同（引擎支持 {@code classpath:} 前缀）。
     */
    private static final String DEFAULT_ENGINE_CONFIG_DIR = BUNDLED_CONFIG_DIR;

    private ServerLauncher() {
    }

    public static void main(String[] args) {
        // 引擎启动失败时 GameServerEngine.start() 会回滚并返回（isRunning=false）而不是抛出；
        // 生产入口必须据此给出非零退出码，否则启动脚本/编排器会把失败当成启动成功。
        if (!launchEngine()) {
            System.exit(1);
        }
    }

    /**
     * 启动服务（不阻塞：引擎自己的非守护线程会让进程活着）。
     *
     * @param args <b>全部忽略</b>（保持「无参数也能起」一致；部署脚本可能还带着历史参数）。
     */
    public static void launch(String... args) {
        launchEngine();
    }

    /**
     * 自有引擎的配置里<b>没有 {@code engine.yaml}</b> 时，返回一条给人看的说明；配置齐了返回 {@code null}。
     *
     * <p><b>为什么要有这条前置检查</b>：缺 {@code engine.yaml} 时引擎会退到默认目录继续往下跑，
     * 随后可能在 proto、处理器或其它配置处失败，报错与真正缺少的文件之间距离很远。
     * 前置检查直接回答「这台机器没有自有引擎那 5 个 yaml」，避免从次生异常倒推配置问题。
     *
     * <p>2026-12-03 起默认值指向模块自己的 {@code classpath:mainserver-config/}，所以这条检查
     * 同时要能回答「classpath 上有没有」。显式 {@code -D} 指向外部目录时仍按文件系统检查。
     *
     * <p>定位：内部实现，纯函数（只读系统属性与文件系统/classpath，不打日志、不起引擎），
     * 因此可以直接用用例断言。
     *
     * @return 说明文本；配置齐了返回 {@code null}
     */
    static String missingEngineYamlMessage() {
        String location = engineConfigLocation();
        if (engineYamlExists(location)) {
            return null;
        }
        return "<ServerLauncher> 选了自有引擎，但配置里没有 engine.yaml：" + engineYamlDisplayPath(location)
                + "（目录来自 -D" + SystemPropertyKeys.CONFIG_PATH + "，未设时是 " + DEFAULT_ENGINE_CONFIG_DIR + "）。"
                + "自有引擎需要 5 个 yaml（engine / observer / extension / handler，可选 transport）；"
                + "默认配置在 mainserver/src/main/resources/mainserver-config/，"
                + "清单见 mainserver/docs/own-engine-deployment.md §1–§4；"
                + "回滚请改用上一版部署件（原有 jar 与启动脚本无需改动），见同一文档 §6。";
    }

    /**
     * 自有引擎实际会读的配置位置：{@code -Dcom.zyd.game.engine.configPath} 优先，空白或未设时取
     * {@value #BUNDLED_CONFIG_DIR}。
     *
     * <p>返回 {@code String} 而不是 {@code Path}：默认值带 {@code classpath:} 前缀，Windows 的
     * {@code Paths.get("classpath:...")} 会因冒号抛 {@code InvalidPathException}。
     *
     * <p>单独抽出来是为了能脱离文件系统断言「解析规则」本身 —— 否则用例得依赖当前工作目录下
     * 恰好没有 {@code config/engine.yaml}，那种断言会在别人的机器上无缘无故变红。
     */
    static String engineConfigLocation() {
        String configured = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        return configured == null || configured.trim().isEmpty()
                ? DEFAULT_ENGINE_CONFIG_DIR : configured.trim();
    }

    /**
     * 把「没显式 {@code -D}」的配置来源补成模块自带的那一份。
     *
     * <p><b>只补空值，不覆盖</b>：部署方用 {@code -D} 指向外部目录时优先级不变。
     * 这一步必须在引擎构造之前执行 —— {@code EngineConfig} 在构造期就把目录算好了。
     *
     * <p>proto 路径同样处理：未显式 {@code -D} 时从 {@code msConfig.xml} 读
     * {@code ProtoDescSetPath} / {@code ProtoMappingPath}。相对路径按仓库根解析，
     * 这样「IDE 从模块目录启动」与「从仓库根启动」指向同一份 {@code proto/}。
     */
    static void applyBundledConfigDefaults() {
        setIfBlank(SystemPropertyKeys.CONFIG_PATH, BUNDLED_CONFIG_DIR);
        setIfBlank(AppConfig.CONFIG_PATH_PROPERTY, BUNDLED_CONFIG_DIR);
        setIfBlank(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, BUNDLED_CONFIG_DIR);
        applyEngineWorkspaceDefault();
        applyProtoPathDefault(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, "ProtoDescSetPath");
        applyProtoPathDefault(SystemPropertyKeys.PROTO_MAPPING_PATH, "ProtoMappingPath");
        applySnapshotJdbcDefaults();
    }

    /**
     * 内容表快照库的默认连接：没显式 {@code -D} 时，用 {@code msWorkspaceConfig.xml} 的资源库连接
     * 推导 {@code platform_config}（同一实例、只换库名），账号/口令沿用 {@code Resource_*}。
     *
     * <p><b>为什么推导而不是再要一套配置</b>：{@code platform_config} 与 {@code resource} 由
     * {@code scripts/init-local-db.ps1} 建在同一实例上；本地开发要「零参数启动」，而部署方把两者
     * 放不同实例时仍可用 {@code -Dcom.zyd.game.configSnapshotJdbcUrl} 覆盖（本方法只补空值）。
     *
     * <p><b>环境名</b>：{@code -Dcom.zyd.game.configEnv} 未设时取 {@code msWorkspaceConfig.xml} 的
     * {@code Config_Env}；两者都没有就保持未设 —— 由 {@code ConfigSnapshotSources} 在
     * {@code materialize()} 时指名报错（<b>不猜环境</b>，猜错会读到别的环境的快照）。
     *
     * <p><b>文件模式不做推导</b>（显式 {@code configSource=file} 或已配 {@code configDir}）：
     * 那些属性在文件模式下用不到，设了只会让「它为什么去连库」变成疑问。
     */
    static void applySnapshotJdbcDefaults() {
        if (isFileModeConfigured()
                || isSet(ConfigSnapshotSources.SNAPSHOT_JDBC_URL_PROPERTY)) {
            return;
        }
        String resourceUrl;
        try {
            resourceUrl = AppConfig.get("Resource_URL");
        } catch (RuntimeException e) {
            // 配置缺失由启动链更早的检查负责（AppConfig 自己会指名缺哪个文件），这里不抢报错。
            return;
        }
        String snapshotUrl = ConfigSnapshotSources.platformConfigUrl(resourceUrl);
        if (snapshotUrl == null) {
            return;
        }
        System.setProperty(ConfigSnapshotSources.SNAPSHOT_JDBC_URL_PROPERTY, snapshotUrl);
        setIfBlank(ConfigSnapshotSources.SNAPSHOT_JDBC_USER_PROPERTY, AppConfig.get("Resource_User"));
        setIfBlank(ConfigSnapshotSources.SNAPSHOT_JDBC_PASSWORD_PROPERTY, resourcePassword());
        setIfBlank(ConfigTablesInitial.CONFIG_ENV_PROPERTY, AppConfig.get("Config_Env"));
    }

    /** 资源库口令：{@code Resource_CipherPwd=true} 时先解成明文（与 {@code ResourceRoot} 同一口径）。 */
    private static String resourcePassword() {
        String password = AppConfig.get("Resource_Password");
        if (password == null) {
            return null;
        }
        if (!Boolean.parseBoolean(AppConfig.get("Resource_CipherPwd"))) {
            return password;
        }
        try {
            return PwdCrypt.decrypt(password);
        } catch (RuntimeException e) {
            throw new IllegalStateException("<ServerLauncher> Resource_Password 解不开："
                    + "Resource_CipherPwd=true 但口令不是 PwdCrypt 的密文格式", e);
        }
    }

    /** 文件模式：显式 {@code configSource=file}，或没写 source 但写了 {@code configDir}。 */
    private static boolean isFileModeConfigured() {
        String source = System.getProperty(ConfigTablesInitial.CONFIG_SOURCE_PROPERTY);
        if (source != null && !source.trim().isEmpty()) {
            return "file".equalsIgnoreCase(source.trim());
        }
        return isSet(ConfigTablesInitial.CONFIG_DIR_PROPERTY);
    }

    private static boolean isSet(String key) {
        String value = System.getProperty(key);
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 引擎工作区目录的默认值：{@code port.txt} / {@code pid.txt} 要写到文件系统目录，
     * 而 {@code classpath:} 不能当目录用（Windows 上 {@code Paths.get("classpath:...")}
     * 直接因冒号抛异常）。所以这里指向临时目录下的固定子目录，并提前创建它。
     *
     * <p><b>为什么给的是「一个不存在的 workspace.yaml」</b>：{@code EngineConfig} 把该文件的
     * <b>父目录</b>当成工作区目录（用来写 port.txt/pid.txt）；而文件本身存在会被当成
     * 「旧版单文件覆盖」并<b>启动失败</b>。
     *
     * <p>这里只准备状态文件目录，<b>不做实例互斥</b>；同目录多个实例会覆盖 port.txt/pid.txt。
     */
    static void applyEngineWorkspaceDefault() {
        String current = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        if (current != null && !current.trim().isEmpty()) {
            return;
        }
        Path runtimeDir = Paths.get(System.getProperty("java.io.tmpdir"), "mainserver-runtime");
        try {
            Files.createDirectories(runtimeDir);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "<ServerLauncher> 无法创建引擎运行时目录（用于 port.txt / pid.txt）：" + runtimeDir, e);
        }
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                runtimeDir.resolve("workspace.yaml").toString());
    }

    private static void setIfBlank(String key, String value) {
        if (value == null) {
            return;
        }
        String current = System.getProperty(key);
        if (current == null || current.trim().isEmpty()) {
            System.setProperty(key, value);
        }
    }

    private static void applyProtoPathDefault(String propertyKey, String appConfigKey) {
        String current = System.getProperty(propertyKey);
        if (current != null && !current.trim().isEmpty()) {
            return;
        }
        String configured;
        try {
            configured = AppConfig.get(appConfigKey);
        } catch (RuntimeException e) {
            // 配置缺失由启动链更早的检查负责（AppConfig 自己会指名缺哪个文件），这里不抢报错。
            return;
        }
        if (configured == null || configured.trim().isEmpty()) {
            return;
        }
        System.setProperty(propertyKey, resolveRepoRelative(configured.trim()));
    }

    /**
     * 把相对路径按仓库根解析；绝对路径与 {@code classpath:} 原样返回。
     *
     * <p>仓库根 = 从 {@code user.dir} 往上找到的第一个包含 {@code game-platform/mainserver/pom.xml}
     * 的目录。找不到时退回 {@code user.dir}（发行包场景：相对路径本来就该相对部署根）。
     *
     * <p><b>按 {@code ;} 分段处理</b>：引擎的两个 proto 路径支持用 {@code ;} 给多个目录
     * （见 {@code CmdPbMessageHandler#splitPaths}），而 {@code Paths.get("a;b")} 在 Windows 上
     * 会把整串当成<b>一个</b>路径（分号是合法文件名字符），于是只有第一段被解析、其余段被拼进
     * 同一个目录名 —— 表现为「配了多个协议面，只有一个被加载」。这里逐段解析再拼回。
     */
    static String resolveRepoRelative(String value) {
        if (value == null) {
            return null;
        }
        String[] parts = value.split(";");
        if (parts.length <= 1) {
            return resolveSinglePath(value.trim());
        }
        StringBuilder resolved = new StringBuilder();
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (resolved.length() > 0) {
                resolved.append(';');
            }
            resolved.append(resolveSinglePath(trimmed));
        }
        return resolved.toString();
    }

    /**
     * 解析单个路径；{@code ;} 分段后的每一段走这里。
     */
    private static String resolveSinglePath(String value) {
        if (value.startsWith("classpath:")) {
            return value;
        }
        Path path = Paths.get(value);
        if (path.isAbsolute()) {
            return value;
        }
        Path root = repoRoot();
        return (root == null ? path.toAbsolutePath() : root.resolve(path)).normalize().toString();
    }

    /**
     * 从 {@code user.dir} 往上找仓库根；找不到返回 {@code null}。
     */
    static Path repoRoot() {
        Path current = Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        for (Path p = current; p != null; p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("game-platform").resolve("mainserver").resolve("pom.xml"))) {
                return p;
            }
        }
        return null;
    }

    private static boolean engineYamlExists(String location) {
        if (location.startsWith("classpath:")) {
            String resource = classpathResource(location, "engine.yaml");
            ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
            if (contextLoader != null && contextLoader.getResource(resource) != null) {
                return true;
            }
            ClassLoader ownLoader = ServerLauncher.class.getClassLoader();
            return ownLoader != null && ownLoader.getResource(resource) != null;
        }
        return Files.isRegularFile(Paths.get(location).resolve("engine.yaml"));
    }

    private static String engineYamlDisplayPath(String location) {
        if (location.startsWith("classpath:")) {
            return "classpath:" + classpathResource(location, "engine.yaml");
        }
        return Paths.get(location).resolve("engine.yaml").toAbsolutePath().toString();
    }

    private static String classpathResource(String dir, String fileName) {
        String base = dir.substring("classpath:".length());
        if (base.startsWith("/")) {
            base = base.substring(1);
        }
        if (!base.isEmpty() && !base.endsWith("/")) {
            base += "/";
        }
        return base + fileName;
    }

    /** 启动指标出口；未配置端口时返回 {@code null}，不改变原有启动行为。 */
    private static MetricsRuntime startMetrics() {
        try {
            return MetricsRuntime.startFromSettings().orElse(null);
        } catch (IOException e) {
            throw new IllegalStateException("<ServerLauncher> Prometheus 指标出口启动失败："
                    + "检查 metrics.port 是否被占用、metrics.bindAddress 是否可绑定（"
                    + "可用 -D" + MetricsConfig.PORT_PROPERTY + " / -D"
                    + MetricsConfig.BIND_ADDRESS_PROPERTY + " 覆盖）", e);
        }
    }

    /**
     * 建引擎 → 启动可选指标出口 → 挂关闭钩子 → 启动。
     *
     * <p><b>为什么不给任何「引擎静态门面」赋值</b>：业务代码只认 {@code ServerContext} 与端口
     * （见 {@code compat} 包），静态门面会让「当前引擎是哪个」变成隐式的全局状态，
     * 而那种状态在用例里几乎不可能被正确装配。
     */
    private static boolean launchEngine() {
        applyBundledConfigDefaults();
        String problem = missingEngineYamlMessage();
        if (problem != null) {
            // 抛而不是只记日志：缺配置时继续往下跑，失败会出现在「端口」相关的报错里（见方法注释），
            // 而真正的原因是少了 yaml —— 那种失败比这里直接停下难查得多。
            throw new IllegalStateException(problem);
        }
        GameServerEngine engine = new GameServerEngine();
        // 指标出口默认关闭（未配 metrics.port 时返回空）；启用时必须在 engine.start() 之前
        // 注册 EngineMetrics，否则启动阶段的会话/帧回调会落到 NOOP。
        MetricsRuntime metrics = startMetrics();
        if (metrics != null) {
            engine.setMetrics(metrics.engineMetrics());
        }
        Runtime.getRuntime().addShutdownHook(new Thread("OwnEngine-ShutdownHookThread") {
            @Override
            public void run() {
                try {
                    engine.shutdown();
                } finally {
                    MetricsRuntime.closeCurrent();
                }
            }
        });
        try {
            engine.start();
        } catch (RuntimeException e) {
            // 引擎没起来时没有 onServerDestroy，这里必须把已监听的 HTTP 端口释放掉。
            MetricsRuntime.closeCurrent();
            throw e;
        }
        boolean started = engine.isRunning();
        MainLogger.defaultLog.info("<ServerLauncher> 引擎已启动（running={}）", started);
        return started;
    }
}