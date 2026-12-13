package com.zyd.game.jdbc.pool;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.Objects;

import org.apache.commons.beanutils.BeanUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * <b>连接池装配</b>：把一份配置变成 {@link HikariDataSource}，与外部 {@code HikariCPConnPool}
 * 的行为一致，只有一处不同 —— <b>驱动类名缺失或加载不到时不强制指定，交给 JDBC 4 自动发现</b>。
 *
 * <h2>为什么要有这一处不同</h2>
 * 驱动类名常常存在数据库里（本仓库是资源库的 {@code ResourceConf} 表的 {@code Driver} 列）。
 * 若装配时<b>无条件</b> {@code setDriverClassName(配置里的值)}，那么「库里写着 MySQL 驱动、
 * classpath 上只有 MariaDB 驱动」时，Hikari 直接抛
 * {@code Failed to load driver class com.mysql.cj.jdbc.Driver} —— 连库都进不去。
 * 更别扭的是：要知道驱动名就得先连库，而连库又需要驱动名，这条链条本来就不该存在。
 *
 * <p>JDBC 4 起驱动 jar 里带 {@code META-INF/services/java.sql.Driver}，
 * {@code DriverManager} 会按 URL 前缀自动挑选驱动。所以<b>不指定驱动类名</b>才是正确形态：
 * classpath 上有哪个驱动就用哪个，配置里写不写、写什么都不影响。
 *
 * <h2>三种情况（{@link #applyDriverIfUsable} 的行为约定）</h2>
 * <ol>
 *   <li>驱动为空 / null → <b>不指定</b>，走自动发现；</li>
 *   <li>驱动非空且能在当前 classpath 上加载 → 照旧指定。保留这条是因为「同一 classpath 上有
 *       多个驱动」时，自动发现按 URL 前缀挑可能挑到不是你想要的那个；</li>
 *   <li>驱动非空但加载不到 → <b>不指定</b>并记一条 WARN。这一条就是「换驱动只换 jar」的实现。</li>
 * </ol>
 *
 * <h2>宽容的边界：URL 必须有人认领</h2>
 * 上面第 3 条不能无限宽容。若配置里指定的是一个<b>特殊驱动</b>（例如 JDBC 监控把驱动换成
 * {@code com.p6spy.engine.spy.P6SpyDriver}、URL 换成 {@code jdbc:p6spy:...}），
 * 而它不在 classpath 上，那么「不指定驱动」也救不回来 —— 没有任何驱动接受那个 URL 前缀。
 * 此时池会建成功、每次取连接都失败（启动正常、业务全挂）。所以
 * {@link #checkUrlServable} 在建池期就判定一次，没人认领就当场失败。
 *
 * <h2>并发</h2>
 * 本类是纯静态工具，无可变状态；{@link HikariDataSource} 自身的并发语义由 Hikari 保证。
 */
public final class HikariPools {

    private static final Logger LOG = LoggerFactory.getLogger(HikariPools.class);

    /** 记录性键：不是池参数，但允许出现在同一段配置里（见 {@link #requireConsumed}）。 */
    private static final java.util.Set<String> RECORD_ONLY_KEYS =
            java.util.Collections.singleton("connPoolClassName");

    private HikariPools() {
    }

    /**
     * 按给定配置建一个连接池。
     *
     * <p><b>调用方必须知道</b>：返回的 {@link HikariDataSource} 由调用方负责 {@code close()}；
     * 池不会自己关。参数为 {@code null} 时的语义与 Hikari 一致（{@code user} / {@code password}
     * 允许为 null，{@code url} 不允许）。
     *
     * @param url              JDBC URL，不能为 null
     * @param user             用户名，可为 null
     * @param password         口令，可为 null
     * @param driver           驱动类名；为空 / 加载不到时按 URL 自动发现（见类注释）
     * @param extraProperties  其余连接池参数，键就是 Hikari 的 setter 名；可为 null。
     *                         {@code poolName} 若在这里给了，优先于 {@code poolNameHint}
     * @param poolNameHint     池名；为 null 时用 {@code "own-" + URL 里的 host:port/db}
     * @return 已启动的连接池
     */
    public static HikariDataSource create(String url, String user, String password, String driver,
                                          Map<String, String> extraProperties, String poolNameHint) {
        Objects.requireNonNull(url, "url");
        HikariConfig config = new HikariConfig();
        applyDriverIfUsable(config, driver, url);
        // 顺序不能颠倒：applyDriverIfUsable 里的 Class.forName 会让「只靠静态块注册、没有
        // META-INF/services 条目」的老驱动变得可被发现，先检查会把这类驱动误判成不存在。
        checkUrlServable(url, driver);
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        populateExtraProperties(config, extraProperties);
        if (config.getPoolName() == null) {
            config.setPoolName(poolNameHint != null ? poolNameHint : "own-" + shortName(url));
        }
        return new HikariDataSource(config);
    }

    /**
     * 建池之前确认「当前 classpath 上确实有驱动能处理这个 URL」。
     *
     * <p><b>为什么需要这一步</b>：
     * {@link #applyDriverIfUsable} 的宽容（加载不到就交给自动发现）有一个副作用：<b>配置里
     * 指定了一个特殊驱动、而它又不在 classpath 上</b>时，池会<b>建成功</b>，失败推迟到第一次
     * {@code getConnection}。实测路径是外部 {@code dbconnector} 的 JDBC 监控开关：
     * 打开 {@code enableJdbcMonitor} 后它把驱动换成 {@code com.p6spy.engine.spy.P6SpyDriver}、
     * URL 换成 {@code jdbc:p6spy:mysql://...}；P6Spy 不在 classpath 时，
     * 外部实现会在建池期抛 {@code Failed to load driver class com.p6spy...}（响亮），
     * 而宽容版会安静地建出一个「每次取连接都报 No suitable driver」的池 ——
     * 症状是启动正常、业务全挂，排查方向会被引到网络与库配置上。
     *
     * <p>所以这里用 {@link DriverManager#getDriver(String)} 做一次判定：
     * 没有任何驱动接受该 URL 就<b>当场失败</b>，而不是留到运行期。
     *
     * <p><b>判据的边界</b>：这一步只证明「有驱动认领这个 URL 前缀」，不证明「连得上」——
     * 网络、库名、账号、口令都还没验证。后者要等第一次真正取连接。
     *
     * @param url     JDBC URL，不能为 null
     * @param driver  配置里的驱动类名（只用于错误信息；可为 null / 空白）
     * @throws IllegalStateException 当前 classpath 上没有任何驱动接受该 URL
     */
    public static void checkUrlServable(String url, String driver) {
        try {
            DriverManager.getDriver(url);
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "<HikariPools> 当前 classpath 上没有任何 JDBC 驱动能处理这个 URL，池会建起来但每次取连接都失败。"
                            + "url=" + url
                            + "，配置里的驱动=" + driver
                            + "。两条修法：① 把能处理该 URL 前缀的驱动 jar 放进 classpath"
                            + "（本工程默认带 MariaDB Connector/J，它只接受 jdbc:mariadb: 前缀，"
                            + "处理 jdbc:mysql: 时 URL 必须带 permitMysqlScheme=true；MySQL 原生驱动则忽略该参数）；"
                            + "② 若驱动 jar 在、只是配置里的类名写错了，改配置（资源库 ResourceConf 的 Driver 列、"
                            + "或连资源库用的 Resource_Driver 文件）而不是改代码。", e);
        }
    }

    /**
     * 决定要不要显式指定驱动类名（三种情况见类注释）。
     *
     * <p><b>为什么不干脆永不指定</b>：显式配置在「同一 classpath 上有多个驱动」时是有意义的，
     * 所以保留「能加载就用」。这个取舍的代价是：配置里写错一个类名不会失败，只会退化成自动发现
     * —— 退化的痕迹就是那条 WARN，不要把它调成 DEBUG。
     *
     * @param config Hikari 配置，就地修改
     * @param driver 配置里的驱动类名，可为 null / 空白
     * @param url    仅用于日志定位，可为 null
     */
    public static void applyDriverIfUsable(HikariConfig config, String driver, String url) {
        if (driver == null || driver.trim().isEmpty()) {
            return;
        }
        String trimmed = driver.trim();
        try {
            Class.forName(trimmed);
            config.setDriverClassName(trimmed);
        } catch (Throwable t) {
            // 不指定驱动，让 DriverManager 按 URL 自动发现。这不是错误：配置里写的是「部署方
            // 原本打算用的驱动」，而当前 classpath 上有另一个能处理该 URL 的驱动 —— 正是要支持的情况。
            LOG.warn("<HikariPools> 配置里的驱动类在 classpath 上加载不到，改为按 URL 自动发现："
                    + "driver={} url={} 原因={}", trimmed, url, t.toString());
        }
    }

    /**
     * 把其余连接池参数搬到 {@link HikariConfig}。
     *
     * <p>属性名就是 Hikari 的 setter 名（配置表已经按这套写好了）；HikariConfig 没有的属性
     * （例如外部装配用的 {@code connPoolClassName}）会被 {@code BeanUtils} 静默忽略。
     *
     * <p><b>为什么不吞掉异常</b>：属性值不合法（例如 {@code maximumPoolSize=abc}）静默忽略，
     * 结果是「配了 200 却按默认 10 跑」，那种问题只会在压测时暴露，而那时已经很难归因到配置。
     */
    public static void populateExtraProperties(HikariConfig config, Map<String, String> properties) {
        if (properties == null || properties.isEmpty()) {
            return;
        }
        try {
            BeanUtils.populate(config, properties);
        } catch (Throwable t) {
            throw new IllegalStateException("<HikariPools> 连接池属性无法应用到 HikariConfig：" + properties, t);
        }
        requireConsumed(config, properties);
    }

    /**
     * <b>配了就必须生效</b>：属性名不是 Hikari 的 setter 时 {@link BeanUtils} 会静默忽略。
     *
     * <p><b>为什么不能静默</b>：写成 {@code maxPoolSize=200}（Hikari 里叫
     * {@code maximumPoolSize}）时，池会按默认值跑，症状是「配了 200 却只有 10 条连接」，
     * 只会在压测或生产高峰暴露，而那时根本不会怀疑到配置键的拼写。
     *
     * <p><b>唯一的白名单</b>：{@code connPoolClassName} —— 它不是池参数，而是「配置里写的是哪个
     * 连接池实现」的记录（建池固定走本类，见 {@code ResourceDbConfigLoader} 的常量注释），
     * 外部装配时代遗留在同一段配置里。其余未知键一律失败。
     *
     * @throws IllegalStateException 有属性既不在 Hikari 的 setter 上、也不是已知的记录性键
     */
    private static void requireConsumed(HikariConfig config, Map<String, String> properties) {
        for (Map.Entry<String, String> entry : properties.entrySet()) {
            String key = entry.getKey();
            if (key == null || RECORD_ONLY_KEYS.contains(key) || "".equals(entry.getValue())) {
                continue;
            }
            if (!hasSetter(config, key)) {
                throw new IllegalStateException("<HikariPools> 连接池属性没有对应的 Hikari 配置项："
                        + key + "=" + entry.getValue() + "（整段=" + properties + "）。"
                        + "拼写错了不会报错、只会按默认值跑 —— 请改成 Hikari 的属性名，或删掉这一行");
            }
        }
    }

    private static boolean hasSetter(HikariConfig config, String key) {
        String setter = "set" + Character.toUpperCase(key.charAt(0)) + key.substring(1);
        for (java.lang.reflect.Method method : config.getClass().getMethods()) {
            if (method.getName().equals(setter) && method.getParameterCount() == 1) {
                return true;
            }
        }
        return false;
    }

    /**
     * 池名用的短标识：从 JDBC URL 里取 {@code host:port/db}，取不到就用整串。
     * 显式给池名是为了在 Hikari 的日志里一眼看出是哪个库（默认名是类名 + 自增，看不出）。
     */
    public static String shortName(String url) {
        if (url == null) {
            return "unknown";
        }
        int idx = url.indexOf("//");
        String rest = idx >= 0 ? url.substring(idx + 2) : url;
        int query = rest.indexOf('?');
        return query >= 0 ? rest.substring(0, query) : rest;
    }
}
