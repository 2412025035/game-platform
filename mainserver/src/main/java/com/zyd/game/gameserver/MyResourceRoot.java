package com.zyd.game.gameserver;

import com.zyd.game.gameserver.config.AppConfig;
import com.zyd.game.gameserver.db.crypto.PwdCrypt;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * <b>资源库入口</b>：把 {@code msConfig.xml} 里的 {@code Resource_*} 六项装配成「能读资源库」的
 * {@link Jdbc} 与「本进程的应用范围」。
 *
 * <p><b>定位</b>：对外是「启动早期唯一能读资源库的地方」。配置表（{@code resourceconf}）、
 * 库组定义（{@code LogicDbSource}）、Redis 节点（{@code RedisSource}）都从这里取连接。
 *
 * <h2>为什么读 {@link AppConfig} 而不是引擎门面</h2>
 * 本类在<b>基础设施第一段</b>就被类初始化，此时引擎还没起来 —— 走门面会直接 NPE，
 * 而现象会被读成「引擎起不来」（2026-11-17 实测）。
 *
 * <h2>口令</h2>
 * {@code Resource_CipherPwd=true} 时 {@code Resource_Password} 是<b>密文</b>，
 * 用 {@link PwdCrypt} 解成明文再交给数据源。解密失败在<b>类初始化期</b>就抛 ——
 * 拖到第一次查表才抛的话，报错点是「某个配置项读不到」，看不出是口令问题。
 * 本类与日志里<b>不出现</b>口令，也不打印完整连接串。
 *
 * <h2>为什么不做连接池</h2>
 * 这里只用于<b>启动期读配置</b>与「配置缓存每 30 秒刷一次」，每次几条短查询；
 * 建池会让「资源库连不上」从一条清晰的启动期异常变成池的初始化超时。
 * 业务库的连接池在 {@code DbManager} 里（Hikari）。
 *
 * <h2>{@code Resource_Driver} 为什么不再读（2026-11-19 改）</h2>
 * 原来把它交给外部 {@code ResourceRoot}（内部 {@code Class.forName}）。现在连接走
 * {@link DriverManagerDataSource}，驱动由 JDBC 4 的 {@code META-INF/services/java.sql.Driver}
 * 按 URL 前缀自动发现 —— 与 {@code data-support} 的 {@code HikariPools} 是同一个决定
 * （理由：配置里写的驱动名常常与 classpath 上的驱动不一致，强制指定会让「换驱动只换 jar」
 * 变成「还要改配置」）。所以这一项<b>配了也不生效</b>；{@code DbDriverPreflight}
 * 会把它作为「配置漂移」报一条 WARN。
 *
 * <p><b>并发</b>：{@link #jdbc()} / {@link #appScopes()} 读的都是类初始化时算好的不可变值；
 * {@code Jdbc} 本身无状态（每次从 {@link DriverManagerDataSource} 取新连接），可跨线程用。
 *
 * <p><b>失败语义</b>：缺 {@code Resource_URL} / {@code Resource_User} 时类初始化直接抛
 * {@link IllegalStateException} 并指名缺哪个键 —— 不静默降级成「内存里没有配置」。
 */
public final class MyResourceRoot {

    private static final Jdbc JDBC;

    private static final String[] APP_SCOPES;

    static {
        String appScopes = AppConfig.get("Resource_AppScopes");
        String url = AppConfig.get("Resource_URL");
        String user = AppConfig.get("Resource_User");
        String password = AppConfig.get("Resource_Password");
        String strCipherPwd = AppConfig.get("Resource_CipherPwd");
        boolean cipherPwd = strCipherPwd != null && !strCipherPwd.isEmpty()
                && Boolean.parseBoolean(strCipherPwd);

        if (url == null || url.isEmpty()) {
            throw new IllegalStateException("<MyResourceRoot> 缺配置项 Resource_URL："
                    + "检查 msConfig.xml（资源库连接串）");
        }
        if (user == null || user.isEmpty()) {
            throw new IllegalStateException("<MyResourceRoot> 缺配置项 Resource_User："
                    + "检查 msConfig.xml（资源库账号）");
        }
        if (cipherPwd) {
            try {
                password = PwdCrypt.decrypt(password);
            } catch (RuntimeException e) {
                throw new IllegalStateException("<MyResourceRoot> Resource_Password 解不开："
                        + "Resource_CipherPwd=true 但口令不是 PwdCrypt 的密文格式", e);
            }
        }

        JDBC = new Jdbc(new DriverManagerDataSource(url, user, password));
        APP_SCOPES = appScopes == null ? new String[0] : appScopes.split("/");
    }

    private MyResourceRoot() {
    }

    /** 资源库连接（只用于启动期与周期刷新的读操作）。 */
    public static Jdbc jdbc() {
        return JDBC;
    }

    /** 本进程的应用范围（{@code Resource_AppScopes} 按 {@code /} 切分）；{@code ScopedConf} 用它过滤行。 */
    public static String[] appScopes() {
        return APP_SCOPES.clone();
    }

    /** 生命周期钩子：本类没有需要显式释放的资源（无池），保留是为了让启动链的调用点不变。 */
    public static void init() {
    }

    /** 生命周期钩子：见 {@link #init()}。 */
    public static void destroy() {
    }
}
