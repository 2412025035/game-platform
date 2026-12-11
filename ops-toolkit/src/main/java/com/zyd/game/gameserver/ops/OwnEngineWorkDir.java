package com.zyd.game.gameserver.ops;

import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.gameserver.config.AppConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 自有引擎探针共用的<b>配置目录</b>：把「生产那两份 XML」复制进来，再补上引擎自己的 5 个 yaml。
 *
 * <p><b>为什么要有这个类</b>：自有引擎下「引擎配置」与「业务配置」是两套文件 ——
 * 引擎读 {@code engine/observer/transport/handler/extension}.yaml，业务读
 * {@code msConfig.xml} + {@code msWorkspaceConfig.xml}（{@link AppConfig}）。任何一个探针自己拼这套目录，
 * 都会与别人漂移一格；而漂移的现象是「探针 A 能跑、探针 B 起不来」，看起来像引擎问题。
 *
 * <p><b>只复制、不改写业务 XML</b>：那两个文件是生产配置的<b>原样副本</b>（探针要验证的就是生产配置能不能跑）。
 * 唯一的例外是 {@code engine.yaml} 里的端口 —— 端口是「这一次运行」的属性，不是环境。
 *
 * <p><b>为什么不设 {@code -D} 里的日志文件</b>：{@code log4j2.xml} 写在目录里并由
 * {@link #applySystemProperties} 指过去，是因为探针要开 DEBUG；生产由部署方给
 * {@code -Dlog4j.configurationFile}。
 */
final class OwnEngineWorkDir {

    /**
     * 自有引擎观察者：把基础设施接到引擎生命周期上（{@code observer.yaml} 的 {@code serverObserver.className}）。
     */
    static final String ENGINE_OBSERVER_CLASS = "com.zyd.game.gameserver.EngineServerObserver";

    /**
     * console-only 的 INFO 日志模板：给「只看 INFO 行能不能看见」的探针用。
     *
     * <p>与下面的 DEBUG 模板分开，是因为把引擎/业务包开 DEBUG 会产生大量分发细节，
     * 而这类探针的判据是「有没有那条 INFO」—— 混进 DEBUG 只会让日志变长，判读不会更准。
     *
     * <p>时间戳带日期与时区偏移：探针日志要能和被测进程的日志、以及线上大盘按时间对齐，
     * 只打 {@code HH:mm:ss.SSS} 时跨天排不了序。
     */
    static final String CONSOLE_LOG4J2_TEMPLATE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Configuration status="WARN">
                <Appenders>
                    <Console name="Console" target="SYSTEM_OUT">
                        <PatternLayout pattern="%d{yyyy-MM-dd'T'HH:mm:ss.SSSXXX} %-5level %logger{24} - %msg%n"/>
                    </Console>
                </Appenders>
                <Loggers>
                    <Root level="INFO">
                        <AppenderRef ref="Console"/>
                    </Root>
                </Loggers>
            </Configuration>
            """;

    private static final String ENGINE_YAML_TEMPLATE = """
            # 只覆盖端口：其余键走引擎默认值
            tcpServerPort: %d
            """;

    private static final String OBSERVER_YAML_TEMPLATE = """
            serverObserver:
              className: "%s"
            """;

    private static final String EXTENSION_YAML_TEMPLATE = """
            extensionFactory:
              extensions:
                - id: 0
                  className: "%s"
            """;

    private static final String EXTENSION_YAML_TEMPLATE_2 = """
            extensionFactory:
              extensions:
                - id: 0
                  className: "%s"
                - id: 1
                  className: "%s"
            """;

    /**
     * 管理通道凭据。三个键必须<b>全配齐</b>才启用普通 admin（fail-closed，见
     * {@code AdminMessageHandler} 的类注释）。正则用<b>单引号</b>：YAML 双引号里 {@code \.} 是非法转义。
     */
    private static final String HANDLER_YAML_TEMPLATE = """
            admin:
              accessibleIpRegex: '^127\\.0\\.0\\.1$'
              user: 'probe_admin'
              password: 'probe_admin_pwd'
            """;

    /**
     * 探针自己的 log4j2：根 INFO，但 {@code com.zyd.game.engine} 与 {@code com.zyd.game.gameserver} 开 DEBUG。
     *
     * <p>为什么要开：引擎把入站帧与分发细节打在 DEBUG 上，业务包那两条 {@code doCloseIOSession} 的
     * DEBUG 行是「会话关闭清理到底跑没跑」的唯一直接证据。用生产那份 INFO 模板会把原因完全藏起来。
     *
     * <p>时间戳同样带日期与时区偏移，理由见 {@link #CONSOLE_LOG4J2_TEMPLATE}。
     */
    private static final String LOG4J2_TEMPLATE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Configuration status="WARN">
                <Appenders>
                    <Console name="Console" target="SYSTEM_OUT">
                        <PatternLayout pattern="%d{yyyy-MM-dd'T'HH:mm:ss.SSSXXX} %-5level %logger{24} - %msg%n"/>
                    </Console>
                </Appenders>
                <Loggers>
                    <Root level="INFO">
                        <AppenderRef ref="Console"/>
                    </Root>
                    <Logger name="com.zyd.game.engine" level="DEBUG"/>
                    <Logger name="com.zyd.game.gameserver" level="DEBUG"/>
                </Loggers>
            </Configuration>
            """;

    private OwnEngineWorkDir() {
    }

    /**
     * 准备一份配置目录。
     *
     * @param workDir          目标目录（不存在会创建）
     * @param sourceConfigDir  含 {@code msConfig.xml} 与 {@code msWorkspaceConfig.xml} 的生产配置目录
     * @param port             引擎监听端口（写进 {@code engine.yaml}）
     * @param extensionClasses 要装的扩展类名（1 或 2 个）
     * @param withAdminConfig  {@code true} 时写 {@code handler.yaml}（管理通道凭据）
     */
    static void prepare(Path workDir, Path sourceConfigDir, int port, String[] extensionClasses,
                        boolean withAdminConfig) throws IOException {
        Files.createDirectories(workDir);
        for (String fileName : new String[]{AppConfig.CONFIG_FILE_NAME, AppConfig.WORKSPACE_CONFIG_FILE_NAME}) {
            Path source = sourceConfigDir.resolve(fileName);
            if (!Files.isRegularFile(source)) {
                throw new IOException("源配置目录里没有 " + fileName + "：" + source.toAbsolutePath());
            }
            Files.copy(source, workDir.resolve(fileName), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        Files.writeString(workDir.resolve("engine.yaml"), String.format(ENGINE_YAML_TEMPLATE, port),
                StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("extension.yaml"),
                extensionClasses.length == 1
                        ? String.format(EXTENSION_YAML_TEMPLATE, extensionClasses[0])
                        : String.format(EXTENSION_YAML_TEMPLATE_2, extensionClasses[0], extensionClasses[1]),
                StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("observer.yaml"),
                String.format(OBSERVER_YAML_TEMPLATE, ENGINE_OBSERVER_CLASS), StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("log4j2.xml"), LOG4J2_TEMPLATE, StandardCharsets.UTF_8);
        if (withAdminConfig) {
            Files.writeString(workDir.resolve("handler.yaml"), HANDLER_YAML_TEMPLATE, StandardCharsets.UTF_8);
        }
        Files.writeString(workDir.resolve("ip_white.txt"), "127.0.0.1" + System.lineSeparator(),
                StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("ip_block.txt"), "", StandardCharsets.UTF_8);
    }

    /**
     * 设好两套引擎共用的系统属性（两套引擎唯一的共同输入）。
     *
     * <p><b>两组属性名不能混</b>：{@code com.zyd.game.engine.*} 是引擎读的，
     * {@code MSSystemPropertyKeys} 里那组是业务侧 {@link AppConfig} 读的。只设一组的表现是
     * 「引擎起来了、业务读不到配置」或反之，而报错都在另一个模块里。
     */
    static void applySystemProperties(Path workDir, Path protoRoot) {
        applySystemProperties(workDir, protoRoot, java.util.List.of());
    }

    /**
     * 与 {@link #applySystemProperties(Path, Path)} 相同，另外把<b>本工程自有</b>的协议资源
     * （{@code game-platform/proto/com/zyd/.../<面>/} 下的 {@code ds/} 与 {@code mapping/}）追加到两个路径里。
     *
     * <p><b>为什么要追加而不是替换</b>：外部工程产出的描述符集与映射表是 CmdPb 能解析
     * 登录等既有 cmd 的前提，我们的协议只是<b>多一份</b>；引擎侧的两个属性支持 {@code ;} 分隔的多路径
     * （见 {@code CmdPbMessageHandler#splitPaths}），且必须一次性交给同一次加载
     * （描述符池是整体替换语义）。
     *
     * <p><b>为什么是列表而不是一个目录</b>：自有协议面已经不止一个（配置握手 {@code 90_1_0}、
     * 玩家邮箱 {@code 90_2_*}、登录 {@code 0_*}），目录按消费方 Java 包摆（见
     * {@code game-platform/proto/README.md}），于是这里天然要接受多个目录。传单个目录的旧写法仍可用 ——
     * 见上面那个重载。
     *
     * @param extraProtoDirs 每个都含 {@code ds/} 与 {@code mapping/}；空表 = 只用外部协议
     */
    static void applySystemProperties(Path workDir, Path protoRoot, java.util.List<Path> extraProtoDirs) {
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, workDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workDir.resolve("workspace.yaml").toString());
        String descPaths = protoRoot.resolve("proto_desc_set").toString();
        String mappingPaths = protoRoot.resolve("proto_mapping").toString();
        for (Path extraProtoDir : extraProtoDirs) {
            descPaths = descPaths + ";" + extraProtoDir.resolve("ds");
            mappingPaths = mappingPaths + ";" + extraProtoDir.resolve("mapping");
        }
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, descPaths);
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, mappingPaths);
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, workDir.toString());
        System.setProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, workDir.toString());
        System.setProperty("log4j.configurationFile", workDir.resolve("log4j2.xml").toString());
    }
}