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
 * <b>运营参数库（{@code platform_config}）的连接配置</b>：从仓库外的 properties 读，缺省不启用。
 *
 * <p><b>与 {@link GameplayConfigDb} 是同一个库、两个用途</b>：玩法配置（按版本下发给客户端）
 * 与运营参数（运维随时改的键）都在 {@code platform_config}，但启用与否<b>互不影响</b> ——
 * 只关心其中一个的部署不该被迫配另一个。所以两者各有自己的 {@code -D} 与 properties 文件。
 *
 * <p><b>为什么默认不启用</b>：与仓库「加密能力默认关闭」同一条 —— 升级一次部署不该因为少配一个键就起不来。
 * 没配时 {@code reload_config} 的应答里写 {@code params=disabled}（明确说没启用，而不是假装有一份空快照）。
 *
 * <p><b>配了就必须生效</b>：文件读不了、缺键、键名写错，一律<b>启动期抛</b>并指名是哪个文件哪个键。
 * 静默退回「不启用」是最坏的一种 —— 运维以为参数能热改，实际从来没读过。
 *
 * <p><b>为什么要 {@code env}</b>：{@code config_param} 的主键第一列是 {@code Env}。
 * 不配环境只能靠猜，而猜错的表现是「读到另一个环境的值」或「一个键都没有」，两者在日志里都像正常。
 *
 * <p><b>口令</b>：只在 {@link #toString()} 里出现键名，不回显值；仓库里不存口令
 * （properties 由部署方放在仓库外）。
 *
 * @param url      JDBC URL
 * @param user     用户名
 * @param password 口令（允许空串，但不允许缺键）
 * @param env      环境名（{@code config_param.Env}），例如 {@code prod}
 * @param driver   驱动类名；空串 = 不显式加载（靠驱动自己的 {@code META-INF/services}）
 */
public record GameParamDb(String url, String user, String password, String env, String driver) {

    /**
     * 配置文件路径的系统属性名。
     *
     * <p><b>为什么公开</b>：部署方要按这个名字设 {@code -D}，使用手册要按它写；
     * 写成包内可见会逼出第二份字符串字面量，而漂移的表现是「设了没生效」。
     */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.params.dbProperties";

    static final String KEY_URL = "url";

    static final String KEY_USER = "user";

    static final String KEY_PASSWORD = "password";

    static final String KEY_ENV = "env";

    static final String KEY_DRIVER = "driver";

    static final Set<String> KNOWN_KEYS =
            new LinkedHashSet<>(List.of(KEY_URL, KEY_USER, KEY_PASSWORD, KEY_ENV, KEY_DRIVER));

    public GameParamDb {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("url 不能为空");
        }
        if (user == null || user.isBlank()) {
            throw new IllegalArgumentException("user 不能为空");
        }
        if (password == null) {
            throw new IllegalArgumentException("password 不能为 null（空口令请显式写空串）");
        }
        if (env == null || env.isBlank()) {
            throw new IllegalArgumentException("env 不能为空（config_param 的主键第一列是 Env，"
                    + "不配只能靠猜，而猜错的表现是「读到另一个环境的值」）");
        }
    }

    /**
     * <b>必须覆写</b>：{@code record} 自动生成的 {@code toString()} 会把 {@code password} 原样打出来，
     * 而配置对象经常被顺手打进日志（「启动参数一览」这类）。
     */
    @Override
    public String toString() {
        return "GameParamDb[url=" + url + ", user=" + user + ", password=***, env=" + env
                + ", driver=" + driver + "]";
    }

    /**
     * 按 {@code -D}{@link #CONFIG_PATH_PROPERTY} 读配置；没设这个属性就是「不启用」。
     *
     * @return 配置；未设置属性时为空
     * @throws UncheckedIOException     文件读不了
     * @throws IllegalArgumentException 键缺失、键名不认识、值非法
     */
    public static Optional<GameParamDb> loadConfigured() {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        if (path == null || path.isBlank()) {
            return Optional.empty();
        }
        Path file = Path.of(path);
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了运营参数库的连接配置 " + file.toAbsolutePath().normalize()
                    + "（来自 -D" + CONFIG_PATH_PROPERTY + "=" + path + "）", e);
        }
        return Optional.of(parse(properties, file));
    }

    /**
     * 解析并校验：一次报出<b>全部</b>问题（一次改一个键再重启，是排查配置问题最慢的方式）。
     *
     * @param properties 已读入的配置
     * @param source     配置文件路径（只用于报错定位）
     * @return 配置
     */
    public static GameParamDb parse(Properties properties, Path source) {
        List<String> problems = new ArrayList<String>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（拼错了？已知键：" + String.join(" / ", KNOWN_KEYS) + "）");
            }
        }
        String url = requireKey(properties, KEY_URL, problems);
        String user = requireKey(properties, KEY_USER, problems);
        String env = requireKey(properties, KEY_ENV, problems);
        String password = properties.getProperty(KEY_PASSWORD);
        if (password == null) {
            problems.add("缺少必填键「" + KEY_PASSWORD + "」（空口令请显式写 " + KEY_PASSWORD + "= 后面留空）");
        }
        if (!problems.isEmpty()) {
            StringBuilder text = new StringBuilder("运营参数库的连接配置有 ").append(problems.size())
                    .append(" 处问题（文件：").append(source.toAbsolutePath().normalize()).append("）：");
            for (String problem : problems) {
                text.append(System.lineSeparator()).append("  - ").append(problem);
            }
            throw new IllegalArgumentException(text.toString());
        }
        return new GameParamDb(url.trim(), user.trim(), password, env.trim(),
                properties.getProperty(KEY_DRIVER, "").trim());
    }

    /**
     * 建一个最简 {@link DataSource}（不池化）。
     *
     * <p><b>为什么不池化</b>：本库只在<b>刷新</b>时用连接（默认 30 秒一次、一次两条 {@code SELECT}）。
     * 接到每条消息都查库的路径上会看到数据库连接数随 QPS 上涨。
     *
     * <p><b>为什么显式加载驱动</b>：{@link DriverManagerDataSource} 自己<b>不</b>加载驱动
     * （它的注释写明「由调用方 {@code Class.forName(driver)}」）。不加载的后果是
     * {@code No suitable driver found for jdbc:mysql://...} —— 那句话指不到「哪个类名写错了」，
     * 而运维的第一反应会是「库没起来」。所以这里显式加载，失败时指名类名。
     *
     * @throws IllegalStateException 驱动类不在 classpath（消息带类名）
     */
    public DataSource dataSource() {
        if (!driver.isEmpty()) {
            try {
                Class.forName(driver);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("运营参数库的驱动类不在 classpath：" + driver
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
