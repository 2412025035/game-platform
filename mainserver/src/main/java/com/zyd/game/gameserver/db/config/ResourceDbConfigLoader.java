package com.zyd.game.gameserver.db.config;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.zyd.game.gameserver.db.DbMonitorPreflight;
import com.zyd.game.gameserver.db.conf.ScopedConf;
import com.zyd.game.gameserver.db.conf.ScopedConf.ConfRow;
import com.zyd.game.gameserver.db.crypto.PwdCrypt;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.RowMapper;

/**
 * 把资源库里的三张表读成<b>配置树</b>：{@code resourceconf} + {@code LogicDbSource} + {@code PhysicalDbSource}。
 *
 * <p><b>定位</b>：退出外部数据库访问层（{@code dbconnector}）的 S2 产物，对应外部的
 * {@code DbResource.reload()}。输出是 {@link DbGroupSpec} 列表，交给 S3 的建池与选库。
 * 本类<b>不建连接、不建池</b>：只读表 + 解析 + 解密，所以可以对着真实资源库单独验证。
 *
 * <p><b>与外部实现逐条对齐的规则</b>（抄错的表现是「连到了别的库」或「池参数不对」）：
 * <ol>
 *   <li>{@code availableDbGroups}（{@code dbGroup} 作用域，默认 {@code resource}）决定<b>哪些库组可用</b>，
 *       逗号分隔、<b>不 trim</b>（与外部一致）；</li>
 *   <li>作用域形状：{@code db} → {@code [库组, 库别名]}；{@code dbGroup} → {@code [库组]}；
 *       {@code connPool} → {@code [物理库名, accountLevel, 库组]}；</li>
 *   <li>{@code connPool/connPoolProperties} 的<b>值是一个 confType 名</b>（默认 {@code connPool}），
 *       真正取属性时用它再查一次；它和 {@code connPool/connPoolClassName} 本身不是池参数，
 *       由本类从取出来的整段里取走（见 {@link #KEY_CONN_POOL_PROPERTIES}）；</li>
 *   <li>{@code url} 里的 {@code ${IP}} / {@code ${Port}} 用物理库定义替换；</li>
 *   <li>{@code accountLevel} 选 {@code PhysicalDbSource.AccountLevel1..3}（越界夹到 1..3）；</li>
 *   <li>口令在 {@code cipherPwd=true} 时用 {@link PwdCrypt} 解密（与外部同一算法，见 {@code PwdCryptTest}）。</li>
 * </ol>
 *
 * <p><b>与外部实现的两处有意差异</b>：
 * <ul>
 *   <li><b>单行解析失败直接抛</b>（外部是 try/catch 后跳过那一行并记 ERROR）。理由：坏掉的那一行
 *       对应的库本来就用不了，跳过只会把失败推到「用到它的时候」；这里抛出的消息带库组与库别名；</li>
 *   <li>加载完成后调用 {@link DbMonitorPreflight}（外部没有这一层）—— 见该类注释。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态工具类；只在启动期调用一次。
 */
public final class ResourceDbConfigLoader {

    /**
     * 库组实现类的<b>缺省值</b>（资源库没写 {@code dbGroupClassName} 时用它）。
     *
     * <p><b>这个字符串是「数据」，不是依赖</b>：基线 {@code resourceconf} 里每一行
     * {@code dbGroupClassName} 写的是一个类名，{@code DbSelector} 只按类名的<b>后缀</b>
     * （{@code SingleDbGroup} / {@code IdSingleDbGroup} / {@code IdSegmentHashDbGroup}）分派算法，
     * 从不加载那个类。所以：
     * <ul>
     *   <li>2026-12-03 把缺省值的前缀换成自有命名空间，<b>不影响</b>任何已配置的库组
     *       （它们自带类名，后缀没变）；</li>
     *   <li>只有「没配这一行」的库组会落到这里的缺省值上 —— 后缀仍是 {@code SingleDbGroup}，
     *       选库算法与改名前完全一致；</li>
     *   <li>诊断输出里看到的就是这个字符串，它现在不再指向任何外部构件。</li>
     * </ul>
     */
    public static final String DEFAULT_DB_GROUP_CLASS = "com.zyd.game.gameserver.db.runtime.SingleDbGroup";

    /**
     * 连接池实现类的缺省值。
     *
     * <p><b>2026-11-19 起这一列不再参与建池</b>：建池固定走 {@code DbManager} + {@code data-support}
     * （HikariCP），所以 {@code connPoolClassName} 改成什么都不影响。保留这个常量是为了
     * 「读出来的配置树字段与配置值一致」（{@code ResourceDbConfigLoaderTest} 逐项对照要用），
     * 以及让「配置里写了什么」在诊断输出里可见。
     */
    public static final String DEFAULT_CONN_POOL_CLASS = "com.zyd.game.gameserver.db.runtime.C3P0ConnPool";

    /**
     * 资源库 {@code connPool} 段里两个<b>不是池参数</b>的键：一个是「用哪个连接池实现」的记录，
     * 一个是「去哪一段取池参数」的指示。它们由本类取走，<b>不会</b>进入 {@link ConnPoolSpec#properties()}
     * —— 建池层（{@code HikariPools}）只认 Hikari 的属性名，没有白名单。
     *
     * <p>以后在 {@code connPool} 段里新增「不是池参数」的键，照这两个的样子在这里取走。
     */
    static final String KEY_CONN_POOL_CLASS_NAME = "connPoolClassName";
    static final String KEY_CONN_POOL_PROPERTIES = "connPoolProperties";

    private static final Set<String> DIRECTIVE_KEYS = new LinkedHashSet<String>(
            Arrays.asList(KEY_CONN_POOL_CLASS_NAME, KEY_CONN_POOL_PROPERTIES));

    private static final String TYPE_DB = "db";
    private static final String TYPE_DB_GROUP = "dbGroup";
    private static final String TYPE_CONN_POOL = "connPool";

    private static final String DEFAULT_AVAILABLE_GROUPS = "resource";
    private static final String DEFAULT_DRIVER = "com.mysql.jdbc.Driver";
    private static final String DEFAULT_URL = "jdbc:mysql://${IP}:${Port}/";
    private static final int DEFAULT_ACCOUNT_LEVEL = 2;

    private ResourceDbConfigLoader() {
    }

    /**
     * 读资源库并装配配置树。
     *
     * @param jdbc      资源库连接（{@code data-support}；调用方给 {@code DataSource}）
     * @param appScopes 应用范围（{@code Resource_AppScopes} 按 {@code /} 切分）—— 决定
     *                  {@code AppScopes} 列里哪些行生效，<b>不能漏传</b>
     * @return 按 {@code LogicDbSource} 返回顺序的库组列表
     * @throws IllegalStateException 配置缺项 / 口令解不开 / 要求开启 JdbcMonitor 但 p6spy 不在
     */
    public static List<DbGroupSpec> load(Jdbc jdbc, String[] appScopes) {
        if (jdbc == null) {
            throw new IllegalArgumentException("<ResourceDbConfigLoader> jdbc 不能为 null");
        }
        ScopedConf conf = ScopedConf.fromRows(appScopes, readResourceConf(jdbc));
        return build(appScopes, conf, readLogicDbs(jdbc),
                new ArrayList<PhysicalDb>(readPhysicalDbs(jdbc).values()));
    }

    /**
     * 把已读出来的行装配成配置树（{@link #load} 读表之后调用的就是它）。
     *
     * <p><b>为什么单独拆出来</b>：{@link #load} 要连库，真实库用例在没有资源库时会被跳过；
     * 「读出来的池参数能不能交给建池层」这类问题于是只能在启动期暴露。这一层只吃行，
     * 用例可以用写死的行把「配置行 → 配置树 → 建池」整条路径跑一遍。
     *
     * @param appScopes  应用范围（见 {@link #load}）
     * @param conf       已解析的 {@code resourceconf}
     * @param logicDbs   {@code LogicDbSource} 的行
     * @param physicalDbs {@code PhysicalDbSource} 的行
     * @return 按 {@code logicDbs} 顺序的库组列表
     */
    static List<DbGroupSpec> build(String[] appScopes, ScopedConf conf, List<LogicDb> logicDbs,
                                   List<PhysicalDb> physicalDbs) {
        Set<String> availableGroups = splitToSet(
                conf.getConfStringValue(TYPE_DB_GROUP, "availableDbGroups", DEFAULT_AVAILABLE_GROUPS, null));
        Map<String, PhysicalDb> physicalDbByName = new LinkedHashMap<String, PhysicalDb>(physicalDbs.size());
        for (PhysicalDb physicalDb : physicalDbs) {
            physicalDbByName.put(physicalDb.name, physicalDb);
        }

        Map<String, GroupBuilder> builders = new LinkedHashMap<String, GroupBuilder>();
        for (LogicDb logicDb : logicDbs) {
            if (!availableGroups.contains(logicDb.groupName)) {
                continue;
            }
            GroupBuilder builder = builders.get(logicDb.groupName);
            if (builder == null) {
                builder = new GroupBuilder(
                        conf.getConfStringValue(TYPE_DB_GROUP, "dbGroupClassName", DEFAULT_DB_GROUP_CLASS,
                                new String[]{logicDb.groupName}),
                        logicDb.groupName,
                        conf.getConfMap(TYPE_DB_GROUP, new String[]{logicDb.groupName}));
                builders.put(logicDb.groupName, builder);
            }
            builder.dbs.add(toDbSpec(conf, logicDb, physicalDbByName));
        }

        List<DbGroupSpec> groups = new ArrayList<DbGroupSpec>(builders.size());
        for (GroupBuilder builder : builders.values()) {
            groups.add(builder.build());
        }
        requireMonitorSupport(groups);
        requireShardingConsistency(groups);
        return groups;
    }

    /**
     * <b>选库配置与物理库清单的交叉校验</b>：{@code DbSelector.validate} 只看库名与组参数，
     * 看不到「这些库背后的物理库到底有几个」。
     *
     * <p>本方法补上那一层：一个库组里，<b>不同库别名指向的不同物理库</b>若少于
     * {@code hashDivisor}，说明「hash 0..divisor-1」这些库里有多个其实落在同一个物理库上
     * —— 多半是 {@code LogicDbSource.PhysicalDbs} 复制粘贴错了。这时数据不会丢（选库仍然唯一），
     * 但「分库」是假象：容量规划、备份、故障隔离都会按错误的假设做。
     *
     * <p>只对 {@code IdSegmentHashDbGroup} 生效（其余算法不看 {@code hashDivisor}）。
     * 与 {@code DbSelector.validate} 一致，这是<b>告警</b>而不是失败：多库指向同一物理库
     * 在测试环境是常见的有意配置。
     */
    static void requireShardingConsistency(List<DbGroupSpec> groups) {
        for (DbGroupSpec group : groups) {
            String className = group.className();
            if (className == null || !className.endsWith("IdSegmentHashDbGroup")) {
                continue;
            }
            Map<String, String> props = group.otherProperties();
            long hashDivisor = Long.parseLong(props.getOrDefault("hashDivisor", "10").trim());
            if (hashDivisor <= 1) {
                continue;
            }
            Set<String> physicalDbs = new LinkedHashSet<String>();
            for (DbSpec db : group.dbs()) {
                for (ConnPoolSpec pool : db.connPools()) {
                    physicalDbs.add(pool.url());
                }
            }
            if (physicalDbs.size() < hashDivisor) {
                MainLogger.defaultLog.warn("<ResourceDbConfigLoader> 分库数与 hashDivisor 不一致：group={} "
                                + "hashDivisor={} 不同物理库只有 {} 个（{}）。检查 LogicDbSource.PhysicalDbs "
                                + "是否复制粘贴错了 —— 多个 hash 落在同一物理库时「分库」只是名字上的",
                        group.groupName(), hashDivisor, physicalDbs.size(), physicalDbs);
            }
        }
    }

    private static DbSpec toDbSpec(ScopedConf conf, LogicDb logicDb, Map<String, PhysicalDb> physicalDbs) {
        String[] dbScopes = {logicDb.groupName, logicDb.aliasName};
        int accountLevel = conf.getConfIntegerValue(TYPE_DB, "accountLevel", DEFAULT_ACCOUNT_LEVEL, dbScopes);
        String driver = conf.getConfStringValue(TYPE_DB, "driver", DEFAULT_DRIVER, dbScopes);
        String urlTemplate = conf.getConfStringValue(TYPE_DB, "url", DEFAULT_URL, dbScopes);
        boolean cipherPwd = conf.getConfBooleanValue(TYPE_DB, "cipherPwd", Boolean.FALSE, dbScopes);
        boolean enableMasterSlave = conf.getConfBooleanValue(TYPE_DB, "enableMasterSlave", Boolean.TRUE, dbScopes);
        boolean enableJdbcMonitor = conf.getConfBooleanValue(TYPE_DB, "enableJdbcMonitor", Boolean.FALSE, dbScopes);
        boolean enableDbMonitor = conf.getConfBooleanValue(TYPE_DB, "enableDbMonitor", Boolean.FALSE, dbScopes);

        List<ConnPoolSpec> connPools = new ArrayList<ConnPoolSpec>(logicDb.physicalDbs.length);
        for (String physicalDbName : logicDb.physicalDbs) {
            PhysicalDb physicalDb = physicalDbs.get(physicalDbName);
            if (physicalDb == null) {
                // 与外部实现一致：物理库没登记就跳过这一个（不是整行失败）
                continue;
            }
            String[] poolScopes = {physicalDbName, String.valueOf(accountLevel), logicDb.groupName};
            String poolClassName = conf.getConfStringValue(TYPE_CONN_POOL, KEY_CONN_POOL_CLASS_NAME,
                    DEFAULT_CONN_POOL_CLASS, poolScopes);
            // 这一行的值本身是一个 confType 名（默认 connPool），真正取属性时用它再查一次
            String propertiesType = conf.getConfStringValue(TYPE_CONN_POOL, KEY_CONN_POOL_PROPERTIES,
                    TYPE_CONN_POOL, poolScopes);
            Map<String, String> properties = withoutDirectives(conf.getConfMap(propertiesType, poolScopes));
            Account account = physicalDb.account(accountLevel, logicDb.groupName, logicDb.aliasName);
            String password = cipherPwd ? PwdCrypt.decrypt(account.password) : account.password;
            String url = urlTemplate.replace("${IP}", physicalDb.ip)
                    .replace("${Port}", String.valueOf(physicalDb.port));
            connPools.add(new ConnPoolSpec(poolClassName, driver, url, account.user, password, properties));
        }
        return new DbSpec(logicDb.aliasName, logicDb.realName, logicDb.groupName, enableDbMonitor,
                enableMasterSlave, enableJdbcMonitor, connPools);
    }

    /**
     * 从取出来的整段配置里去掉「怎么读配置」的两个指示键，剩下的才是池参数。
     *
     * <p>{@code connPoolProperties} 的值指向 {@code connPool} 自身时（缺省就是这样），这个键会和真正的
     * 池参数落在同一段里。不去掉的话，它会一路传到建池层，被 {@code HikariPools} 当成拼写错误 ——
     * 2026-12-13 实测：资源库里有这一行时，进程在 {@code ZoneService.init} 建池处启动失败。
     */
    private static Map<String, String> withoutDirectives(Map<String, String> section) {
        Map<String, String> properties = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> entry : section.entrySet()) {
            if (!DIRECTIVE_KEYS.contains(entry.getKey())) {
                properties.put(entry.getKey(), entry.getValue());
            }
        }
        return properties;
    }

    private static void requireMonitorSupport(List<DbGroupSpec> groups) {
        for (DbGroupSpec group : groups) {
            for (DbSpec db : group.dbs()) {
                DbMonitorPreflight.require(group.groupName(), db.aliasName(), db.enableJdbcMonitor());
            }
        }
    }

    private static List<ConfRow> readResourceConf(Jdbc jdbc) {
        return jdbc.query("SELECT ConfType, ConfScopes, AppScopes, ConfKey, ConfValue FROM resourceconf",
                new RowMapper<ConfRow>() {
                    @Override
                    public ConfRow map(ResultSet rs) throws SQLException {
                        return new ConfRow(rs.getString("AppScopes"), rs.getString("ConfType"),
                                rs.getString("ConfScopes"), rs.getString("ConfKey"), rs.getString("ConfValue"));
                    }
                });
    }

    private static List<LogicDb> readLogicDbs(Jdbc jdbc) {
        return jdbc.query("SELECT AliasName, RealName, GroupName, PhysicalDbs FROM logicdbsource",
                new RowMapper<LogicDb>() {
                    @Override
                    public LogicDb map(ResultSet rs) throws SQLException {
                        String physicalDbs = rs.getString("PhysicalDbs");
                        return new LogicDb(rs.getString("AliasName"), rs.getString("RealName"),
                                rs.getString("GroupName"),
                                physicalDbs == null ? new String[0] : trimSplit(physicalDbs, "/"));
                    }
                });
    }

    private static Map<String, PhysicalDb> readPhysicalDbs(Jdbc jdbc) {
        List<PhysicalDb> list = jdbc.query(
                "SELECT Name, IP, Port, AccountLevel1, AccountLevel2, AccountLevel3 FROM physicaldbsource",
                new RowMapper<PhysicalDb>() {
                    @Override
                    public PhysicalDb map(ResultSet rs) throws SQLException {
                        return new PhysicalDb(rs.getString("Name"), rs.getString("IP"), rs.getInt("Port"),
                                rs.getString("AccountLevel1"), rs.getString("AccountLevel2"),
                                rs.getString("AccountLevel3"));
                    }
                });
        Map<String, PhysicalDb> map = new LinkedHashMap<String, PhysicalDb>(list.size());
        for (PhysicalDb physicalDb : list) {
            map.put(physicalDb.name, physicalDb);
        }
        return map;
    }

    private static String[] trimSplit(String raw, String separator) {
        String[] parts = raw.trim().split(separator);
        for (int i = 0; i < parts.length; i++) {
            parts[i] = parts[i].trim();
        }
        return parts;
    }

    /** 与外部实现一致：逗号分隔、<b>不 trim</b>（尾随空格会被当成另一个组名）。 */
    private static Set<String> splitToSet(String raw) {
        return new LinkedHashSet<String>(Arrays.asList(raw.split(",")));
    }

    /** {@code LogicDbSource} 的一行。 */
    static final class LogicDb {

        private final String aliasName;
        private final String realName;
        private final String groupName;
        private final String[] physicalDbs;

        LogicDb(String aliasName, String realName, String groupName, String[] physicalDbs) {
            this.aliasName = aliasName;
            this.realName = realName;
            this.groupName = groupName;
            this.physicalDbs = physicalDbs;
        }
    }

    /** {@code PhysicalDbSource} 的一行：IP / Port / 三档账号。 */
    static final class PhysicalDb {

        private final String name;
        private final String ip;
        private final int port;
        private final String[] accounts;

        PhysicalDb(String name, String ip, int port, String level1, String level2, String level3) {
            this.name = name;
            this.ip = ip;
            this.port = port;
            this.accounts = new String[]{level1, level2, level3};
        }

        /**
         * 取该档账号（{@code user/password}）。
         *
         * <p>越界夹到 1..3 —— 与外部实现 {@code Math.min(2, Math.max(accountLevel - 1, 0))} 一致。
         * 格式不对（没有 {@code /}）时<b>直接抛</b>并指名库：外部会在构造 {@code UserPassword} 时
         * 抛 {@code ArrayIndexOutOfBoundsException}，那个报错看不出是哪一行配置。
         */
        Account account(int accountLevel, String groupName, String aliasName) {
            int index = Math.min(2, Math.max(accountLevel - 1, 0));
            String raw = accounts[index];
            if (raw == null || raw.indexOf('/') < 0) {
                throw new IllegalStateException("<ResourceDbConfigLoader> 物理库「" + name + "」的 AccountLevel"
                        + (index + 1) + " 不是「user/password」格式（库组=" + groupName + " 库=" + aliasName + "）");
            }
            String[] parts = raw.split("/");
            return new Account(parts[0], parts[1]);
        }
    }

    private static final class Account {

        private final String user;
        private final String password;

        private Account(String user, String password) {
            this.user = user;
            this.password = password;
        }
    }

    private static final class GroupBuilder {

        private final String className;
        private final String groupName;
        private final Map<String, String> otherProperties;
        private final List<DbSpec> dbs = new ArrayList<DbSpec>();

        private GroupBuilder(String className, String groupName, Map<String, String> otherProperties) {
            this.className = className;
            this.groupName = groupName;
            this.otherProperties = otherProperties;
        }

        DbGroupSpec build() {
            return new DbGroupSpec(className, groupName, otherProperties, dbs);
        }
    }
}
