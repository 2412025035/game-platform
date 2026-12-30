package com.zyd.game.gameserver.ops;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

/**
 * <b>运维脚本的缺省路径</b>：让探针与离线工具在「参数一个都不写」时也能跑起来。
 *
 * <h2>为什么需要它</h2>
 * 探针与 DDL 工具原来每个都要 {@code --source-config-dir} + {@code --proto-root}
 * （或 {@code --workspace-config} / {@code --db-properties}）。这些路径在一次会话里是<b>固定的</b>，
 * 每跑一次都要重新敲两三个长路径，既容易写错，也让「换一台机器」变成改一长串命令。
 * 现在把固定值写进工作目录下的 {@code ops.properties}（模板见本模块根的
 * {@code ops.properties.example}），命令行就只剩「这一次真的不同」的参数。
 *
 * <h2>取值顺序（先命中先用）</h2>
 * <ol>
 *   <li>命令行参数 —— 由各入口自己解析，<b>给了就不再问本类</b>；</li>
 *   <li>系统属性 {@code -Dops.<key>=...}；</li>
 *   <li>环境变量 {@code OPS_<KEY>}（key 转成大写、点换下划线）；</li>
 *   <li>{@code ops.properties} 里的 {@code <key>=...}；文件位置：环境变量
 *       {@code OPS_PROPERTIES} 指定的路径，否则工作目录下的 {@code ops.properties}；</li>
 *   <li>工作目录的启发式（见各方法）。</li>
 * </ol>
 *
 * <p><b>相对路径按谁解析</b>：来自 properties 文件的相对路径按<b>该文件所在目录</b>解析
 * （否则「文件放在别处、从别处启动」会得到两套结果）；来自系统属性 / 环境变量的按<b>工作目录</b>解析。
 *
 * <p><b>口令不在这里</b>：本类只解析<b>路径</b>。库口令仍只从仓库外的 properties 读
 * （见 {@code LocalResourceDbInitializer} / {@code DdlBatchMain}），本文件可以进版本库。
 *
 * <p><b>并发</b>：纯静态、只读文件；每次调用都重新读一次 {@code ops.properties}
 * （脚本是单次进程，读文件的开销可以忽略；不缓存是为了让「改了文件再跑一次」一定生效）。
 */
public final class OpsEnv {

    /** 缺省文件名：放在工作目录（通常是 {@code game-platform/}）下。 */
    public static final String FILE_NAME = "ops.properties";

    /** 指向另一个 properties 文件的环境变量（多套环境并存时用）。 */
    public static final String FILE_ENV = "OPS_PROPERTIES";

    private OpsEnv() {
    }

    /**
     * 生产配置目录：含 {@code msConfig.xml} 与 {@code msWorkspaceConfig.xml}。
     *
     * <p>键：{@code configDir}（别名 {@code sourceConfigDir}）。
     * 都没配时：工作目录里有 {@code msConfig.xml} 就用工作目录，否则返回 {@code null}。
     */
    public static Path configDir() {
        Path configured = resolve("configDir", "CONFIG_DIR", "sourceConfigDir");
        if (configured != null) {
            return configured;
        }
        Path cwd = Paths.get("").toAbsolutePath().normalize();
        return Files.isRegularFile(cwd.resolve("msConfig.xml")) ? cwd : null;
    }

    /**
     * 协议根目录：当前仓库的 {@code proto/}（含各协议面的 {@code ds/*.ds} 与 {@code mapping/*.xml}）。
     *
     * <p>键：{@code protoRoot}。都没配时：向上找当前仓库的 {@code proto/}（须含 .ds 与 mapping/*.xml），
     * 否则返回 {@code null}。
     */
    public static Path protoRoot() {
        Path configured = resolve("protoRoot", "PROTO_ROOT", null);
        if (configured != null) {
            return configured;
        }
        Path cursor = Paths.get("").toAbsolutePath().normalize();
        while (cursor != null) {
            Path proto = cursor.resolve("proto").normalize();
            if (Files.isDirectory(proto) && hasExtension(proto, ".ds") && hasExtension(proto, ".xml")) {
                return proto;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    /**
     * 数据库连接 properties（仓库外；键 {@code url} / {@code user} / {@code password}）。
     *
     * <p>键：{@code dbProperties}（别名 {@code credentials}）。
     * 都没配时：工作目录下的 {@code platform-db.properties}，不存在则返回 {@code null}。
     */
    public static Path dbProperties() {
        Path configured = resolve("dbProperties", "DB_PROPERTIES", "credentials");
        if (configured != null) {
            return configured;
        }
        Path candidate = Paths.get("").toAbsolutePath().normalize().resolve("platform-db.properties");
        return Files.isRegularFile(candidate) ? candidate : null;
    }

    /**
     * {@code msWorkspaceConfig.xml} 的完整路径（{@code ResourceDbProbe} 用）。
     *
     * <p>键：{@code workspaceConfig}。都没配时：{@link #configDir()} 下的
     * {@code msWorkspaceConfig.xml}；拿不到配置目录时返回 {@code null}。
     */
    public static Path workspaceConfig() {
        Path configured = resolve("workspaceConfig", "WORKSPACE_CONFIG", null);
        if (configured != null) {
            return configured;
        }
        Path configDir = configDir();
        return configDir == null ? null : configDir.resolve("msWorkspaceConfig.xml");
    }

    /**
     * {@code game-platform/db} 目录（含 {@code schema/}）。
     *
     * <p>键：{@code schemaDir}。都没配时：工作目录下的 {@code db}，其次 {@code ../db}；
     * 都找不到返回 {@code null}（由调用方按自己的缺省处理）。
     */
    public static Path schemaDir() {
        Path configured = resolve("schemaDir", "SCHEMA_DIR", null);
        if (configured != null) {
            return configured;
        }
        Path cwd = Paths.get("").toAbsolutePath().normalize();
        if (Files.isDirectory(cwd.resolve("db").resolve("schema"))) {
            return cwd.resolve("db");
        }
        if (Files.isDirectory(cwd.resolve("..").resolve("db").resolve("schema"))) {
            return cwd.resolve("..").resolve("db").normalize();
        }
        return null;
    }

    /**
     * 说明「怎么配」，用于入口在拿不到路径时的错误提示。
     *
     * <p>只列三条最省事的做法：命令行写一次、{@code ops.properties} 写一次、环境变量写一次。
     * 不在提示里展开全部键 —— 那会让真正要看的「缺了哪个」被淹没。
     */
    public static String hint(String key, String commandLineOption) {
        return "缺 " + commandLineOption + "：三种给法任选其一 ——"
                + "① 命令行 " + commandLineOption + "=<路径>；"
                + "② 工作目录 " + FILE_NAME + " 里写 " + key + "=<路径>；"
                + "③ 环境变量 OPS_" + envSuffix(key) + "=<路径>。"
                + "模板见 game-platform/ops-toolkit/ops.properties.example";
    }

    private static Path resolve(String key, String envSuffix, String aliasKey) {
        String value = System.getProperty("ops." + key);
        if (isBlank(value)) {
            value = System.getenv("OPS_" + envSuffix);
        }
        if (isBlank(value)) {
            value = readProperties().getProperty(key);
        }
        if (isBlank(value) && aliasKey != null) {
            value = readProperties().getProperty(aliasKey);
        }
        if (isBlank(value)) {
            return null;
        }
        Path path = Paths.get(value.trim());
        if (path.isAbsolute()) {
            return path.normalize();
        }
        // 相对路径：来自 properties 文件时按文件目录，来自环境变量/系统属性时按工作目录。
        Path base = propertiesFile() == null
                ? Paths.get("").toAbsolutePath().normalize()
                : propertiesFile().toAbsolutePath().normalize().getParent();
        return base.resolve(path).normalize();
    }

    private static boolean hasExtension(Path root, String suffix) {
        try (var walk = Files.walk(root)) {
            return walk.anyMatch(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(suffix));
        } catch (IOException e) {
            return false;
        }
    }

    private static String envSuffix(String key) {
        StringBuilder suffix = new StringBuilder();
        for (char ch : key.toCharArray()) {
            if (Character.isUpperCase(ch)) {
                suffix.append('_');
            }
            suffix.append(Character.toUpperCase(ch));
        }
        return suffix.toString();
    }

    private static Properties readProperties() {
        Path file = propertiesFile();
        Properties properties = new Properties();
        if (file == null) {
            return properties;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            // 文件存在但读不了：直接抛，避免「配了却没生效」被当成「没配」。
            throw new IllegalStateException("<OpsEnv> 读不了 " + file + "：" + e.getMessage(), e);
        }
        return properties;
    }

    private static Path propertiesFile() {
        String configured = System.getenv(FILE_ENV);
        if (!isBlank(configured)) {
            Path path = Paths.get(configured.trim());
            return path.isAbsolute() ? path : Paths.get("").toAbsolutePath().resolve(path).normalize();
        }
        Path candidate = Paths.get("").toAbsolutePath().normalize().resolve(FILE_NAME);
        return Files.isRegularFile(candidate) ? candidate : null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
