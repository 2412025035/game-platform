package com.zyd.game.gameserver.zone.config;

import com.zyd.game.gameserver.db.TableNames;
import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.RowVisitor;
import com.zyd.game.gameserver.log.MainLogger;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>区服配置加载器</b>：从资源库读出合服单元与区服配置，建立双向链接，并提供心跳写入。
 *
 * <p><b>它负责的三件事</b>：
 * <ol>
 *   <li>读 {@code ZoneUnit} + {@code ZoneMergeRecord} → 建 {@link ZoneUnitConfig}；</li>
 *   <li>读 {@code ZoneConfig} → {@link ZoneConfigRow} 映射 → 挂到单元上（{@code addZoneConfig} 会回填反向链接）；</li>
 *   <li>心跳：把"我在哪、我在线多少人"写进 {@code ZoneState}（{@code REPLACE}，主键 {@code (ZoneId, ImageId)}）。</li>
 * </ol>
 *
 * <p><b>为什么"单元不存在"只打 WARN 不抛</b>：配置里可能先加了区服、后加单元（发布顺序由运维决定），
 * 那一刻起服务是"少一个服"而不是"起不来"。打 WARN 并跳过，比让整台机器起不来更符合线上要求 ——
 * 但 WARN 里必须带 {@code zoneId} / {@code zoneUnitId}，否则没人知道少了哪个服。
 *
 * <p><b>为什么没有战区匹配</b>：外部实现在加载末尾调 {@code WarZoneUpdater} 生成战区
 * （{@code cross_zone_matching}，约 2,300 行）。本模块的战区已由 {@code warzone} + {@code server-rpc}
 * 模块承载，{@code zone} 包里那套空骨架（策略工厂 / 覆盖核对 / 旧战区配置类型）已在
 * 2026-12-01 删除 —— 它登记 0 个 tag，遍历不到任何东西、产出恒为空。接回时走新战区模块，
 * 不要在这里重新挂接缝。
 *
 * <p><b>心跳周期 5 秒、死亡判定 15 秒</b>：与外部实现一致（{@code HEART_BEAT_PERIOD_SECONDS * 3}）。
 * 死亡判定是"三倍心跳"—— 单次丢包不该让区服从列表里消失。
 *
 * <p><b>并发</b>：无状态（只有两个 {@code Db} 引用），可共享；{@link Db} 自身线程安全。
 * 但 {@link #loadZoneConfigList()} <b>每次调用都新建一套配置对象</b>，不要在热路径上反复调
 * （它是启动期/热更期的一次性动作）。
 */
public final class ZoneLoader implements ZoneConfigSource {

    /** 心跳周期（秒）。 */
    public static final int HEART_BEAT_PERIOD_SECONDS = 5;

    /** 超过心跳的 3 倍时间没上报即判定该镜像死亡（单次丢包不该让区服消失）。 */
    public static final int DEATH_TIME_SECONDS = HEART_BEAT_PERIOD_SECONDS * 3;

    private static final String SELECT_ZONE_ID_TO_RESOURCE_ID =
            "SELECT ZoneId,ZoneUnitId FROM `zoneconfig`";

    private static final String SELECT_ZONE_CONFIG = "SELECT *,NOW() AS NowDateTime FROM `zoneconfig`";

    private static final String SELECT_ZONE_RESOURCE = "SELECT * FROM `zoneunit`";

    /** 节点目录（{@code nodeId → 对外地址}）。归属判断不再比较 host:port，地址只用于回给客户端与互调。 */
    private static final String SELECT_NODE_CONFIG = "SELECT * FROM `nodeconfig`";

    /** 全量单元 → 归属节点（跨进程投递用；只查两列）。 */
    private static final String SELECT_UNIT_NODE_ID = "SELECT ZoneUnitId,NodeId FROM `zoneunit`";

    /**
     * <b>启用中</b>的区服 → 单元（跨进程投递用）。
     *
     * <p><b>为什么必须带 {@code IsUsing > 0}</b>：已停用但<b>没被合服</b>的区号不该能被路由 ——
     * 它的玩家登录会被 {@code ZoneUnitConfig#isUserInZone} 拒绝，若这里仍把区号映射到单元，
     * 「反查单元」与「能否登录」就会给出两个答案。已合服的老区走合服重定向索引
     * （{@code ZoneRedirectIndex}），不需要这一行。
     */
    private static final String SELECT_ACTIVE_ZONE_ID_TO_RESOURCE_ID =
            "SELECT ZoneId,ZoneUnitId FROM `zoneconfig` WHERE `IsUsing` > 0";

    /** 全部区服（含 {@code IsUsing=0} 的已合服老区）的开服时间：按「玩家原始区」算开服天数要用。 */
    private static final String SELECT_ZONE_OPEN_TIME = "SELECT ZoneId, OpenDateTime FROM `zoneconfig`";

    private static final String SELECT_ZONE_MERGE_RECORD =
            "SELECT * FROM `zonemergerecord` ORDER BY `RecordDateTime` ASC";

    private static final String CREATE_ZONE_MERGE_RECORD = "CREATE TABLE IF NOT EXISTS `zonemergerecord`"
            + "(`TaskIdentifier` varchar(50) NOT NULL,`RecordDateTime` datetime NOT NULL,"
            + "`FromZoneRIds` varchar(5000) NOT NULL,`ToZoneRId` int(10) unsigned NOT NULL,"
            + "`ToZoneIds` varchar(5000) NOT NULL,`FromZoneIds` varchar(5000) NOT NULL,"
            + "`EnableActivity` tinyint(3) unsigned NOT NULL DEFAULT '1',"
            + "PRIMARY KEY (`TaskIdentifier`)) ENGINE=InnoDB DEFAULT CHARSET=utf8";

    private static final String INSERT_ZONE_MERGE_RECORD = "INSERT INTO `zonemergerecord`"
            + "(`TaskIdentifier`,`RecordDateTime`,`FromZoneRIds`,`ToZoneRId`,`ToZoneIds`,`FromZoneIds`)"
            + "VALUES(?,?,?,?,?,?)";

    private static final String DELETE_ZONE_MERGE_RECORD =
            "DELETE FROM `zonemergerecord` WHERE `TaskIdentifier`=?";

    private static final String REPLACE_ZONE_STATE = "REPLACE `zonestate`"
            + "(ZoneId, ImageId, Host, Port, CurUserCount, MaxUserCount, LatestHit)VALUES(?,?,?,?,?,?,NOW())";

    /** 资源库（{@code ZoneConfig} / {@code ZoneUnit} / {@code ZoneMergeRecord}）。 */
    private final Db db;

    /** 听诊器库（{@code ZoneState}：心跳）。与资源库可以是同一台。 */
    private final Db stethoscopeDb;

    /**
     * @param db            资源库连接（{@code DbNames.RESOURCE}）
     * @param stethoscopeDb 心跳库连接（外部实现是 {@code HeartbeatDbManager.getHeartbeatDb()}）
     */
    public ZoneLoader(Db db, Db stethoscopeDb) {
        this.db = db;
        this.stethoscopeDb = stethoscopeDb;
    }

    /** {@code zoneId → zoneUnitId} 的轻量映射（只查两列，用于不需要完整配置的场景）。 */
    public Map<Integer, Integer> loadZoneId2ZoneUnitIdMap() {
        Map<Integer, Integer> result = new HashMap<Integer, Integer>();
        db.getMasterDbCommands().executeQuery(SELECT_ZONE_ID_TO_RESOURCE_ID, new RowVisitor() {
            @Override
            public void visitRow(ResultSet resultSet) throws SQLException {
                result.put(resultSet.getInt("ZoneId"), resultSet.getInt("ZoneUnitId"));
            }
        });
        return result;
    }

    /**
     * <b>启用中</b>的区服 → 单元（跨进程投递用；含别的进程承载的区，<b>不含</b>停用/已合服老区）。
     *
     * <p>已合服老区的区号由 {@code ZoneTopologySnapshot} 里的合服重定向索引回答，不在这张表里 ——
     * 这张表只回答「哪些区号现在是活的」。两者合并后才是完整的「userId → 单元」。
     */
    @Override
    public Map<Integer, Integer> loadZoneIdToUnitIdMap() {
        final Map<Integer, Integer> result = new HashMap<Integer, Integer>();
        db.getMasterDbCommands().executeQuery(SELECT_ACTIVE_ZONE_ID_TO_RESOURCE_ID, new RowVisitor() {
            @Override
            public void visitRow(ResultSet resultSet) throws SQLException {
                result.put(resultSet.getInt("ZoneId"), resultSet.getInt("ZoneUnitId"));
            }
        });
        return result;
    }

    /**
     * 全量「单元 → 节点」（跨进程投递用）。
     *
     * <p><b>为什么单独一条轻量 SQL</b>：{@link #loadZoneUnitConfigMap()} 会连带读合服记录、
     * 建配置对象；跨进程路由只需要 {@code NodeId} 一个整数。
     */
    @Override
    public Map<Integer, Integer> loadUnitIdToNodeIdMap() {
        final Map<Integer, Integer> result = new HashMap<Integer, Integer>();
        db.getMasterDbCommands().executeQuery(SELECT_UNIT_NODE_ID, new RowVisitor() {
            @Override
            public void visitRow(ResultSet resultSet) throws SQLException {
                result.put(resultSet.getInt("ZoneUnitId"), resultSet.getInt("NodeId"));
            }
        });
        return result;
    }

    /**
     * 全部区服（含 {@code IsUsing=0} 的已合服老区）的开服时间。
     *
     * <p><b>不过滤 IsUsing 正是它存在的理由</b>：老区被合掉后，玩家仍以它为「原始区」，
     * 开服天数要按它的开服时间算，否则合服会让玩家的活动进度跟着目标单元走。
     */
    @Override
    public Map<Integer, Date> loadZoneOpenTimeMap() {
        Map<Integer, Date> result = new HashMap<Integer, Date>();
        db.getMasterDbCommands().executeQuery(SELECT_ZONE_OPEN_TIME, new RowVisitor() {
            @Override
            public void visitRow(ResultSet resultSet) throws SQLException {
                Date openDateTime = resultSet.getTimestamp("OpenDateTime");
                if (openDateTime != null) {
                    result.put(resultSet.getInt("ZoneId"), openDateTime);
                }
            }
        });
        return result;
    }

    /** 合服记录（按记录时间升序；表不存在时返回空列表而不是抛）。 */
    public List<ZoneMergeRecord> loadZoneMergeRecordList() {
        if (!tableExists(db, "zonemergerecord")) {
            return Collections.emptyList();
        }
        final List<ZoneMergeRecord> result = new ArrayList<ZoneMergeRecord>();
        db.getMasterDbCommands().executeQuery(SELECT_ZONE_MERGE_RECORD, new RowVisitor() {
            @Override
            public void visitRow(ResultSet resultSet) throws SQLException {
                result.add(toMergeRecord(resultSet));
            }
        });
        return Collections.unmodifiableList(result);
    }

    /**
     * 一条合服记录。
     *
     * <p>{@code EnableActivity} 用 {@code getInt(...) != 0}，<b>不是</b> {@code Boolean.parseBoolean} ——
     * 后者会把 {@code "1"} 读成 {@code false}（配置缓存那次踩过同一个坑）。
     * 列不存在时按 {@code true}（外部实现的口径：老库没有这一列时默认允许活动）。
     */
    static ZoneMergeRecord toMergeRecord(ResultSet resultSet) throws SQLException {
        boolean enableActivity = true;
        try {
            enableActivity = resultSet.getInt("EnableActivity") != 0;
        } catch (SQLException missingColumn) {
            enableActivity = true;
        }
        return new ZoneMergeRecord(
                resultSet.getString("TaskIdentifier"),
                resultSet.getTimestamp("RecordDateTime"),
                splitToIntList(resultSet.getString("FromZoneRIds")),
                resultSet.getInt("ToZoneRId"),
                splitToIntList(resultSet.getString("ToZoneIds")),
                splitToIntList(resultSet.getString("FromZoneIds")),
                enableActivity);
    }

    /** 逗号分隔的数字串 → 整数列表；空/非法项<b>跳过</b>（与外部实现 {@code splitAnd2Int} 一致）。 */
    static List<Integer> splitToIntList(String text) {
        if (text == null || text.isEmpty()) {
            return Collections.emptyList();
        }
        List<Integer> result = new ArrayList<Integer>();
        for (String part : text.split(",")) {
            try {
                result.add(Integer.valueOf(part.trim()));
            } catch (NumberFormatException ignored) {
                // 外部实现同样跳过：合服记录里的 id 段是运维手填的，个别脏值不该让整个加载失败
            }
        }
        return Collections.unmodifiableList(result);
    }

    /** 合服单元配置（{@code zoneUnitId → 配置}），合服记录已按目标单元过滤好。 */
    public Map<Integer, ZoneUnitConfig> loadZoneUnitConfigMap() {
        List<ZoneMergeRecord> mergeRecords = loadZoneMergeRecordList();
        final List<ZoneUnitRow> rows = new ArrayList<ZoneUnitRow>();
        db.getMasterDbCommands().executeQuery(SELECT_ZONE_RESOURCE, new RowVisitor() {
            @Override
            public void visitRow(ResultSet resultSet) throws SQLException {
                rows.add(new ZoneUnitRow(
                        resultSet.getInt("ZoneUnitId"),
                        resultSet.getInt("NodeId"),
                        resultSet.getString("ZoneDbName"),
                        resultSet.getString("RedisNodeNames")));
            }
        });
        Map<Integer, ZoneUnitConfig> result = new HashMap<Integer, ZoneUnitConfig>(rows.size());
        for (ZoneUnitRow row : rows) {
            result.put(row.zoneUnitId, new ZoneUnitConfig(row.zoneUnitId, row.zoneDbName,
                    row.redisNodeNames, mergeRecords, row.nodeId));
        }
        return result;
    }

    /**
     * 节点目录（{@code nodeId → 对外地址}，资源库 {@code nodeconfig} 表）。
     *
     * <p><b>读失败就抛</b>：目录为空时「归属判断找不到节点地址」会退化成「登录返回的地址是空的」，
     * 而那条错误发生在登录路径上、离这里很远。这里让它以「加载失败」的形式立刻暴露。
     */
    public NodeDirectory loadNodeDirectory() {
        final Map<Integer, NodeDirectory.Node> nodes = new LinkedHashMap<Integer, NodeDirectory.Node>();
        db.getMasterDbCommands().executeQuery(SELECT_NODE_CONFIG, new RowVisitor() {
            @Override
            public void visitRow(ResultSet resultSet) throws SQLException {
                int nodeId = resultSet.getInt("NodeId");
                nodes.put(Integer.valueOf(nodeId), new NodeDirectory.Node(nodeId,
                        resultSet.getString("TcpHostPort"), resultSet.getString("PeerHostPort")));
            }
        });
        return NodeDirectory.of(nodes);
    }

    /**
     * 全部区服配置（{@code ignoreNotUsing=true} 时跳过停用的）。
     *
     * <p>这是 {@link ZoneConfigSource} 的入口：管理者只需要"当前应该存在的区服"。
     */
    @Override
    public List<ZoneConfig> loadZoneConfigList(boolean ignoreNotUsing) {
        Map<Integer, ZoneUnitConfig> resources = loadZoneUnitConfigMap();
        final List<ZoneConfig> all = new ArrayList<ZoneConfig>();
        db.getMasterDbCommands().executeQuery(SELECT_ZONE_CONFIG, new RowVisitor() {
            @Override
            public void visitRow(ResultSet resultSet) throws SQLException {
                all.add(ZoneConfigRow.from(resultSet));
            }
        });

        List<ZoneConfig> result = new ArrayList<ZoneConfig>(all.size());
        for (ZoneConfig zoneConfig : all) {
            if (ignoreNotUsing && !zoneConfig.isUsing()) {
                continue;
            }
            ZoneUnitConfig resource = resources.get(zoneConfig.getZoneUnitId());
            if (resource == null) {
                // 只 WARN 不抛：少一个服 vs 整台机器起不来，线上要前者。
                MainLogger.defaultLog.warn("<ZoneLoader> 区服引用的合服单元不存在，该服本次不加载：zoneId={} zoneName={} zoneUnitId={}",
                        zoneConfig.getZoneId(), zoneConfig.getName(), zoneConfig.getZoneUnitId());
                continue;
            }
            resource.addZoneConfig(zoneConfig);
            result.add(zoneConfig);
        }
        return result;
    }

    /** 全部区服配置（含停用的），已挂到各自的合服单元上。 */
    public List<ZoneConfig> loadZoneConfigList() {
        return loadZoneConfigList(false);
    }

    /** 心跳周期（毫秒）。 */
    public int getHeartbeatPeriodMS() {
        return HEART_BEAT_PERIOD_SECONDS * 1000;
    }

    /**
     * 上报一批区服镜像的在线情况（{@code REPLACE ZoneState}）。
     *
     * <p>空列表时<b>不发 SQL</b>：没有区服时 {@code REPLACE} 一条都不写，但发出去仍占一次往返，
     * 而心跳是每 5 秒一次的高频动作。
     */
    public void keepHeartbeat(List<ZoneImageInfo> zoneImageInfoList) {
        if (zoneImageInfoList == null || zoneImageInfoList.isEmpty()) {
            return;
        }
        Collection<Object[]> params = new ArrayList<Object[]>(zoneImageInfoList.size());
        for (ZoneImageInfo info : zoneImageInfoList) {
            params.add(new Object[] {info.zoneId, info.imageId, info.host, info.port,
                    info.curUserCount, info.maxUserCount});
        }
        stethoscopeDb.getMasterDbCommands().executeCommand(REPLACE_ZONE_STATE, params);
    }

    /** 追加一条合服记录（表不存在时先建）。 */
    public void insertZoneMergeRecord(String taskIdentifier, Date recordDateTime,
                                      List<Integer> fromZoneRIdList, int toZoneRId,
                                      List<Integer> toZoneIdList, List<Integer> fromZoneIdList) {
        if (!tableExists(db, "zonemergerecord")) {
            db.getMasterDbCommands().executeCommand(CREATE_ZONE_MERGE_RECORD);
        }
        db.getMasterDbCommands().executeCommand(INSERT_ZONE_MERGE_RECORD, new Object[] {
                taskIdentifier, recordDateTime, join(fromZoneRIdList), toZoneRId,
                join(toZoneIdList), join(fromZoneIdList)});
    }

    /** 删除一条合服记录（表不存在时是空操作）。 */
    public void deleteZoneMergeRecord(String taskIdentifier) {
        if (!tableExists(db, "zonemergerecord")) {
            return;
        }
        db.getMasterDbCommands().executeCommand(DELETE_ZONE_MERGE_RECORD, new Object[] {taskIdentifier});
    }

    private static String join(List<Integer> values) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < values.size(); index++) {
            if (index > 0) {
                builder.append(',');
            }
            builder.append(values.get(index));
        }
        return builder.toString();
    }

    /**
     * 表是否存在。
     *
     * <p>{@code SHOW TABLES LIKE} 而不是查 {@code information_schema}：外部实现就是这条，
     * 而且它只依赖当前连接的库，不需要额外的元数据权限。
     */
    private static boolean tableExists(Db db, String tableName) {
        // 入口就要求小写：lctn=0 下 SHOW TABLES LIKE 是大小写敏感的，驼峰会被判成「表不存在」
        // 而静默跳过（合服记录被当成没这张表）。让它当场失败，比悄悄少读一段数据好查得多。
        TableNames.requireLowerSnakeCase(tableName, "ZoneLoader.tableExists");
        final String[] found = new String[1];
        db.getMasterDbCommands().executeQuery("SHOW TABLES LIKE '" + tableName + "'", new RowVisitor() {
            @Override
            public void visitRow(ResultSet resultSet) throws SQLException {
                found[0] = resultSet.getString(1);
            }
        });
        return found[0] != null && !found[0].isEmpty();
    }

    /** {@code ZoneUnit} 一行（内部用；不暴露成公共类型，避免又多一个"配置类"）。 */
    private static final class ZoneUnitRow {

        private final int zoneUnitId;

        private final int nodeId;

        private final String zoneDbName;

        private final String redisNodeNames;

        ZoneUnitRow(int zoneUnitId, int nodeId, String zoneDbName, String redisNodeNames) {
            this.zoneUnitId = zoneUnitId;
            this.nodeId = nodeId;
            this.zoneDbName = zoneDbName;
            this.redisNodeNames = redisNodeNames;
        }
    }

    /**
     * <b>{@code ZoneConfig} 一行的映射</b>：把 {@code SELECT *,NOW() AS NowDateTime FROM ZoneConfig}
     * 的结果读成 {@link ZoneConfig}。
     *
     * <p><b>为什么和加载器放一起</b>：映射只服务这一个加载器，且它有三处"看着像样板、其实是契约"的
     * 地方（可选列、库时间、玩家库别名）—— 单独成文件时没人会顺手看它，合进加载器后"读到什么"与"怎么组装"
     * 就在同一个文件里。用例仍可单独钉住映射（见 {@code ZoneConfigRowTest}）。
     *
     * <p><b>三处契约</b>：
     * <ol>
     *   <li><b>{@code ZoneDisplayId} / {@code EnableLimitRegister} / {@code UserDbAlias} 是可选列</b>
     *       （后来的 ALTER 加的）：缺列时分别按 {@code 0}（回落到 zoneId）、{@code false}（不限制注册）、
     *       {@code null}（按 {@code user_z<zoneId>} 推导）处理，这样旧库也能起来。
     *       判据是<b>列存在性</b>，不是"值是不是 0"；</li>
     *   <li><b>{@code UserDbAlias} 空串视为"没覆写"</b>：{@link ZoneConfig} 构造器会把空白归一成
     *       {@code null}。若把空串当成有效别名，玩家会去连一个名字为空的库；</li>
     *   <li><b>{@code NowDateTime} 来自 SQL 的 {@code NOW()}</b>：它是"读配置那一刻的库时间"，
     *       {@code isAtRunTime()} / {@code isDisplayTime()} 都用它。别改成 {@code new Date()} ——
     *       多机时钟不一致时，"同一时刻不同进程对是否在运行期给出不同答案"。</li>
     * </ol>
     *
     * <p><b>拆分口径照抄外部实现</b>：{@code Tags} 按 {@code "#"} 拆，<b>不过滤空项</b>
     * （{@code String.split} 的语义）。配置里多一个逗号会得到一个空串，
     * 这比静默丢更能暴露写错。
     *
     * <p><b>为什么不再读 {@code HostPort4*}</b>：本机归属改由 {@code ZoneUnit.NodeId} 决定
     * （见 {@code LocalZoneMatcher#byNodeId}）。{@code HostPort4MainServer} 那条「逐字比较 host:port」
     * 的口径已经删除 —— 地址属于部署数据，不该决定区服归属。
     *
     * <p><b>并发</b>：无可变状态；只读传入的 {@link ResultSet}（调用方持有它）。
     */
    static final class ZoneConfigRow {

        private ZoneConfigRow() {
        }

        /**
         * 把当前行读成一个 {@link ZoneConfig}。
         *
         * <p>返回对象的合服单元链接<b>还没设</b>（{@code getResourceConfig() == null}）——
         * 加载器在建好单元配置之后调 {@link ZoneConfig#setResourceConfig(ZoneUnitConfig)} 回填。
         *
         * @param resultSet 定位在目标行上的结果集（列名大小写不敏感）
         */
        static ZoneConfig from(ResultSet resultSet) throws SQLException {
            int zoneId = resultSet.getInt("ZoneId");
            String zoneName = resultSet.getString("Name");
            int zoneUnitId = resultSet.getInt("ZoneUnitId");
            Date openDateTime = resultSet.getTimestamp("OpenDateTime");
            boolean using = resultSet.getInt("IsUsing") > 0;

            java.sql.ResultSetMetaData metaData = resultSet.getMetaData();
            boolean hasDisplayId = containsColumn(metaData, "ZoneDisplayId");
            boolean hasEnableLimitRegister = containsColumn(metaData, "EnableLimitRegister");
            boolean hasUserDbAlias = containsColumn(metaData, "UserDbAlias");

            int zoneDisplayId = hasDisplayId ? resultSet.getInt("ZoneDisplayId") : 0;
            boolean enableLimitRegister = hasEnableLimitRegister && resultSet.getInt("EnableLimitRegister") > 0;
            String userDbAlias = hasUserDbAlias ? resultSet.getString("UserDbAlias") : null;

            int curRegisterCount = resultSet.getInt("CurRegisterCount");
            int maxRegisterCount = resultSet.getInt("MaxRegisterCount");
            int maxOnlineCount = resultSet.getInt("MaxOnlineCount");
            Date displayStartDateTime = resultSet.getTimestamp("DisplayStartDateTime");
            Date displayEndDateTime = resultSet.getTimestamp("DisplayEndDateTime");
            Date runStartDateTime = resultSet.getTimestamp("RunStartDateTime");
            Date runEndDateTime = resultSet.getTimestamp("RunEndDateTime");

            String stateExpression = resultSet.getString("StateExpression");
            String markExpression = resultSet.getString("MarkExpression");
            Date nowDateTime = resultSet.getTimestamp("NowDateTime");
            java.util.Set<String> tags = new java.util.LinkedHashSet<String>(
                    splitKeepEmpty(resultSet.getString("Tags"), "#"));
            int batchId = resultSet.getInt("BatchId");

            return new ZoneConfig(zoneId, zoneName, zoneDisplayId, zoneUnitId,
                    openDateTime, using, enableLimitRegister,
                    curRegisterCount, maxRegisterCount, maxOnlineCount,
                    displayStartDateTime, displayEndDateTime,
                    runStartDateTime, runEndDateTime,
                    stateExpression, markExpression,
                    nowDateTime, tags, batchId, userDbAlias);
        }

        /**
         * 列是否存在（按 {@code getColumnLabel}，大小写不敏感）。
         *
         * <p>外部实现用 {@code DbUtil.containsColumnName}；这里自己实现，是为了不把那个外部工具引进
         * 一条"读配置"的路径（它还会在别处被替换掉）。
         */
        static boolean containsColumn(java.sql.ResultSetMetaData metaData, String columnName) throws SQLException {
            for (int columnIndex = 1; columnIndex <= metaData.getColumnCount(); columnIndex++) {
                if (columnName.equalsIgnoreCase(metaData.getColumnLabel(columnIndex))) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 按分隔符拆分并<b>保留空项</b>（{@code String.split} 语义）。
         *
         * <p>{@code null} / 空串返回空列表；末尾的连续分隔符会被 {@code split} 丢掉（Java 语义），
         * 这是可接受的 —— 外部实现同样如此。
         */
        static List<String> splitKeepEmpty(String text, String separator) {
            if (text == null || text.isEmpty()) {
                return Collections.emptyList();
            }
            return Collections.unmodifiableList(new ArrayList<String>(java.util.Arrays.asList(text.split(separator))));
        }
    }

    /**
     * <b>一次心跳上报的区服在线快照</b>：这个进程上、这个区服、当前在线多少人、上限多少。
     *
     * <p><b>为什么要有 {@code imageId}</b>：同一个区服可以有多份"镜像"（同一份数据被多个进程挂载，
     * 例如灰度/多活）。{@code ZoneState} 的主键是 {@code (ZoneId, ImageId)}，
     * 所以上报时必须带上自己是第几号镜像 —— 少了它，两个进程会互相覆盖对方的在线数。
     *
     * <p><b>不可变</b>：所有字段 {@code final}。心跳每 {@code heartbeatPeriodMS} 构造一批，
     * 交给写库线程后不再修改；可变对象会让"读到一半被改"变成偶发数据错误。
     *
     * <p><b>并发</b>：不可变，可被任意线程共享。
     */
    public static final class ZoneImageInfo implements java.io.Serializable {

        private static final long serialVersionUID = 2192277670595130256L;

        public final int zoneId;

        public final int imageId;

        public final String host;

        public final int port;

        public final int curUserCount;

        public final int maxUserCount;

        public ZoneImageInfo(int zoneId, int imageId, String host, int port, int curUserCount, int maxUserCount) {
            this.zoneId = zoneId;
            this.imageId = imageId;
            this.host = host;
            this.port = port;
            this.curUserCount = curUserCount;
            this.maxUserCount = maxUserCount;
        }

        @Override
        public String toString() {
            return "ZoneImageInfo[zoneId=" + zoneId + ", imageId=" + imageId
                    + ", host=" + host + ", port=" + port
                    + ", curUserCount=" + curUserCount + ", maxUserCount=" + maxUserCount + ']';
        }
    }
}
