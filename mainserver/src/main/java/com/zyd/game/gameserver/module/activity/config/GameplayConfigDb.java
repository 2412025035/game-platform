package com.zyd.game.gameserver.module.activity.config;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

import javax.sql.DataSource;

import com.zyd.game.jdbc.DriverManagerDataSource;

/**
 * <b>玩法配置库（{@code platform_config}）的连接配置</b>：从仓库外的 properties 读，缺省不启用。
 *
 * <p><b>为什么不用资源库那套配置树</b>：{@code platform_config} 是 <b>game-platform 自己的库</b>
 * （表见 {@code db/schema/11-platform_config.schema.sql}），它不在外部工程
 * {@code msWorkspaceConfig.xml} 的库组表里 —— 那套配置树描述的是<b>外部工程的库</b>，
 * 往里塞一个我们自己的库，等于让部署方去改一份不属于我们的配置。
 *
 * <p><b>为什么默认不启用</b>：与仓库「加密能力默认关闭」同一条 —— 升级一次部署不该因为少配一个键就起不来。
 * 没配时 {@code reload_config} 照常刷新两张配置表，只是应答里写
 * {@code gameplayConfig=disabled}（明确说没启用，而不是假装成功）。
 *
 * <p><b>配了就必须生效</b>：文件读不了、缺键、键名写错，一律<b>启动期抛</b>并指名是哪个文件哪个键。
 * 静默退回「不启用」是最坏的一种 —— 运维以为玩法配置在热更，实际从来没读过。
 *
 * <p><b>口令</b>：本类只在 {@link #toString()} 里出现键名，不回显值；{@link DriverManagerDataSource}
 * 自己会把口令打码。仓库里不存口令（properties 由部署方放在仓库外）。
 * @param url      JDBC URL
 * @param user     用户名
 * @param password 口令（允许空串，但不允许缺键）
 * @param driver   驱动类名；空串 = 不显式加载（靠驱动自己的 {@code META-INF/services}）
 */
public record GameplayConfigDb(String url, String user, String password, String driver) {

    /**
     * 配置文件路径的系统属性名。
     *
     * <p><b>为什么公开</b>：部署方要按这个名字设 {@code -D}，使用手册要按它写；
     * 写成包内可见会逼出第二份字符串字面量，而漂移的表现是「设了没生效」。
     */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.gameplayConfig.dbProperties";

    static final String KEY_URL = "url";

    static final String KEY_USER = "user";

    static final String KEY_PASSWORD = "password";

    static final String KEY_DRIVER = "driver";

    static final Set<String> KNOWN_KEYS =
            new LinkedHashSet<>(List.of(KEY_URL, KEY_USER, KEY_PASSWORD, KEY_DRIVER));

    public GameplayConfigDb {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("url 不能为空");
        }
        if (user == null || user.isBlank()) {
            throw new IllegalArgumentException("user 不能为空");
        }
        if (password == null) {
            throw new IllegalArgumentException("password 不能为 null（空口令请显式写空串）");
        }
        driver = driver == null ? "" : driver.trim();
    }

    /** 兼容省略 {@code driver} 的构造（空串 = 不显式加载，依赖驱动的 {@code META-INF/services}）。 */
    public GameplayConfigDb(String url, String user, String password) {
        this(url, user, password, "");
    }

    /**
     * <b>必须覆写</b>：{@code record} 自动生成的 {@code toString()} 会把 {@code password} 原样打出来，
     * 而配置对象经常被顺手打进日志（「启动参数一览」这类）。这里把口令打码，
     * 与 {@link DriverManagerDataSource#toString()} 同一处置。
     *
     * <p>这条不是洁癖：一次「把配置对象打进日志」就会让明文口令进日志文件与收集系统，
     * 而改口令的代价远大于这里多写三行。
     */
    @Override
    public String toString() {
        return "GameplayConfigDb[url=" + url + ", user=" + user + ", password=***, driver=" + driver + "]";
    }

    /**
     * 按系统属性读配置。
     *
     * @return 未配置（属性为空）时返回 {@link Optional#empty()}
     * @throws IllegalArgumentException 配置了但不合法（消息里带文件路径与全部问题）
     * @throws UncheckedIOException     文件读不了
     */
    public static Optional<GameplayConfigDb> loadConfigured() {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        if (path == null || path.isBlank()) {
            return Optional.empty();
        }
        Path file = Path.of(path);
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了玩法配置库的连接配置 " + file.toAbsolutePath().normalize()
                    + "（来自 -D" + CONFIG_PATH_PROPERTY + "=" + path + "）", e);
        }
        return Optional.of(parse(properties, file));
    }

    /**
     * 解析并校验：一次报出<b>全部</b>问题（与 {@code PeerServiceConfig} 同一做法 ——
     * 一次改一个键再重启，是排查配置问题最慢的方式）。
     *
     * @param properties 已读入的配置
     * @param source     配置文件路径（只用于报错定位）
     */
    public static GameplayConfigDb parse(Properties properties, Path source) {
        List<String> problems = new ArrayList<String>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（拼错了？已知键：" + String.join(" / ", KNOWN_KEYS) + "）");
            }
        }
        String url = requireKey(properties, KEY_URL, problems);
        String user = requireKey(properties, KEY_USER, problems);
        String password = properties.getProperty(KEY_PASSWORD);
        if (password == null) {
            problems.add("缺少必填键「" + KEY_PASSWORD + "」（空口令请显式写 " + KEY_PASSWORD + "= 后面留空）");
        }
        if (!problems.isEmpty()) {
            StringBuilder text = new StringBuilder("玩法配置库的连接配置有 ").append(problems.size())
                    .append(" 处问题（文件：").append(source.toAbsolutePath().normalize()).append("）：");
            for (String problem : problems) {
                text.append(System.lineSeparator()).append("  - ").append(problem);
            }
            throw new IllegalArgumentException(text.toString());
        }
        return new GameplayConfigDb(url.trim(), user.trim(), password,
                properties.getProperty(KEY_DRIVER, "").trim());
    }

    /**
     * 建一个最简 {@link DataSource}（不池化）。
     *
     * <p><b>为什么不池化</b>：本库只在<b>刷新</b>时用连接（默认 30 秒一次、一次一条 {@code SELECT}）。
     * 接到每条消息都查库的路径上会看到数据库连接数随 QPS 上涨（见 {@link DriverManagerDataSource}）。
     *
     * <p><b>为什么显式加载驱动</b>：{@link DriverManagerDataSource} 自己<b>不</b>加载驱动
     * （它的注释写明「由调用方 {@code Class.forName(driver)}」）。此前 {@code driver} 只登记在
     * {@link #KNOWN_KEYS} 里却从未加载，换驱动或 URL 形态时会报 {@code No suitable driver}
     * 而不指名类名；这里与 {@link GameParamDb#dataSource()} 对齐，显式加载并在缺失时指名类名。
     *
     * @throws IllegalStateException 驱动类不在 classpath（消息带类名）
     */
    public DataSource dataSource() {
        if (!driver.isEmpty()) {
            try {
                Class.forName(driver);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("玩法配置库的驱动类不在 classpath：" + driver
                        + "（检查 properties 里的 " + KEY_DRIVER + "，以及发行包是否带了该驱动 jar）", e);
            }
        }
        return new DriverManagerDataSource(url, user, password);
    }

    private static String requireKey(Properties properties, String key, List<String> problems) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            problems.add("缺少必填键「" + key + "」");
            return null;
        }
        return value;
    }
}
