package com.zyd.game.gameserver.zone.merge;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>服共有表的合服策略注册表</b>：启动期登记，运行期 {@link #seal()} 封印。
 *
 * <h2>为什么登记之后要封印</h2>
 * 合服预检（{@link #validateAgainstTables}）的可信度取决于「登记表在合服期间不变」。
 * 若运行期还能登记，那么「预检通过 → 合服开始」之间新加的一行就可能漏合，
 * 而漏合的表现是<b>数据静默消失</b>（源库整个删掉、目标库里没有）。所以封印之后登记直接抛，
 * 与 {@code PeerOperations} 的取舍一致：这条约束说不清，就用异常说。
 *
 * <h2>为什么按「小写表名」去重</h2>
 * MySQL 在 Linux 上库名/表名区分大小写，而配置与代码里同一张表可能写成
 * {@code C_ZoneCounter}（外部工程的写法）或 {@code c_zonecounter}（本工程的约定）。
 * 两种写法登记两次会让「一张表两套规则」悄悄生效 —— 谁先谁后取决于登记顺序。
 * 眼下 {@link #requireLowerSnakeCase} 已经直接拒绝大写表名，所以去重键的小写化是<b>第二道</b>
 * 防线：将来若有人放宽登记校验（例如允许自动规范化），这条去重仍然挡得住。
 *
 * <h2>为什么只校验「库里有表但没登记」</h2>
 * 反向（登记了但库里没有）是允许的：新功能上线时表可能还没建，合服时跳过即可。
 * 而「有表没登记」必须拦 —— 那正是漏合。
 *
 * <p><b>并发</b>：登记与封印用 {@link ReentrantLock} 互斥（本模块禁用 {@code synchronized}）；
 * 封印后的读走不可变快照，无锁。
 */
public final class ZoneMergeRegistry {

    private final ReentrantLock lock = new ReentrantLock();

    /** 小写表名 → 参与方（保持登记顺序，报表输出稳定）。 */
    private final Map<String, ZoneMergeParticipant> participants =
            new LinkedHashMap<String, ZoneMergeParticipant>();

    private volatile boolean sealed;

    /** 空注册表（未登记任何表）。 */
    public static ZoneMergeRegistry empty() {
        return new ZoneMergeRegistry();
    }

    /**
     * 登记一张表。
     *
     * @throws IllegalArgumentException 表名为空 / 不是全小写下划线 / 说明为空
     * @throws IllegalStateException    已经封印，或同一张表（忽略大小写）被登记了两次
     */
    public void register(ZoneMergeParticipant participant) {
        if (participant == null) {
            throw new IllegalArgumentException("<ZoneMergeRegistry> participant 不能为 null");
        }
        String tableName = requireLowerSnakeCase(participant.tableName());
        String key = tableName.toLowerCase(Locale.ROOT);
        lock.lock();
        try {
            if (sealed) {
                throw new IllegalStateException("<ZoneMergeRegistry> 已经封印，不能再登记：table=" + tableName
                        + "。运行期新增表会让「预检通过 → 合服开始」之间漏合，表现是数据静默消失；"
                        + "要加表请重启进程");
            }
            ZoneMergeParticipant previous = participants.get(key);
            if (previous != null) {
                throw new IllegalStateException("<ZoneMergeRegistry> 同一张表被登记了两次：table=" + tableName
                        + " 已有规则=" + previous.policy() + " 本次规则=" + participant.policy()
                        + "。谁生效取决于登记顺序 —— 先删掉重复的那一处");
            }
            // 先查后放：直接 put 再抛会把已有规则换成这次的规则，
            // 于是「抛了异常但状态已经变了」—— 调用方捕获后继续启动，用的是谁也没审过的那条规则。
            participants.put(key, participant);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 封印：此后不允许再登记。
     *
     * <p><b>幂等</b>：重复调用不抛（启动链上可能有多个模块各自调一次）。
     */
    public void seal() {
        lock.lock();
        try {
            sealed = true;
        } finally {
            lock.unlock();
        }
    }

    /** 是否已封印。 */
    public boolean sealed() {
        return sealed;
    }

    /** 已登记的全部参与方（登记顺序）。 */
    public List<ZoneMergeParticipant> participants() {
        lock.lock();
        try {
            return Collections.unmodifiableList(new ArrayList<ZoneMergeParticipant>(participants.values()));
        } finally {
            lock.unlock();
        }
    }

    /** 已登记的表数（诊断用）。 */
    public int size() {
        lock.lock();
        try {
            return participants.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 用 {@code zone_u<unitId>} 库里的<b>真实表名</b>对账：检出「库里有、但没登记合服策略」的表。
     *
     * <p><b>为什么必须调用</b>：这是唯一能发现「新加了一张服共有表、忘了登记合服规则」的检查。
     * 没有它，合服流程会把源库整个删掉，而新表的数据<b>从未被读过</b> —— 事后无法恢复。
     *
     * @param actualTables 库里的真实表名（大小写不敏感；{@code null} 视为空集）
     * @throws IllegalStateException 存在未登记的表（消息里列出<b>全部</b>漏网的表名，按字母序）
     */
    public void validateAgainstTables(Collection<String> actualTables) {
        if (actualTables == null || actualTables.isEmpty()) {
            return;
        }
        TreeSet<String> missing = new TreeSet<String>();
        lock.lock();
        try {
            for (String table : actualTables) {
                if (table == null || table.isBlank()) {
                    continue;
                }
                // 不 trim：库里的表名带首尾空白时，它本来就不是已登记的那张表
                // （MySQL 的表名不会带空白，真带上了说明有人手工建错了），
                // trim 会把它算成「已登记」，漏合就被掩盖了。报出来让运维看见。
                String key = table.toLowerCase(Locale.ROOT);
                if (!participants.containsKey(key)) {
                    missing.add(key);
                }
            }
        } finally {
            lock.unlock();
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("<ZoneMergeRegistry> 有 " + missing.size()
                    + " 张服共有表没有登记合服策略：" + missing
                    + "。漏登记 = 合服时这张表不会被搬运，而源库随后会被删除 —— 数据永久丢失。"
                    + "先在启动期登记它（ZoneMergeParticipant），不要靠事后补");
        }
    }

    /**
     * 内置的默认登记（现有的两张区服库表）。
     *
     * <p><b>这两条是「起步值」不是定论</b>：{@code c_zonecounter} 按同键相加、
     * {@code os_zoneobjectstorage} 目标优先，都是最保守的选择。业务确认后应替换成真实规则。
     *
     * @return 已登记并封印的注册表
     */
    public static ZoneMergeRegistry withDefaults() {
        ZoneMergeRegistry registry = new ZoneMergeRegistry();
        registry.register(ZoneMergeParticipant.of("c_zonecounter", ZoneMergePolicy.MERGE_KV_SUM,
                "区服计数器（主键 ZoneId+Key）：合服后同 Key 的计数相加，保留累计值"));
        registry.register(ZoneMergeParticipant.of("os_zoneobjectstorage", ZoneMergePolicy.MERGE_KV_KEEP_TARGET,
                "区服对象存储（主键 ZoneId+Key）：目标单元的键优先，源独有的键补入，避免覆盖目标已有状态"));
        registry.seal();
        return registry;
    }

    /**
     * 表名合法性：全小写下划线（不依赖 {@code lower_case_table_names=1}）。
     *
     * <p><b>不 trim</b>：带首尾空白的表名一律拒绝，而不是「悄悄按 trim 后的名字登记」。
     * 名字里多一个空格几乎只可能是配置里手打的笔误，而按 trim 登记的结果是：
     * 预检报表打印的是 {@code guild}，真实意图（或另一处配置）却是 {@code " guild"}，
     * 两边对不上时没人看得出差别。拒绝掉，让它在启动期就报出来。
     */
    static String requireLowerSnakeCase(String tableName) {
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("<ZoneMergeRegistry> 表名不能为空");
        }
        if (!tableName.matches("[a-z][a-z0-9_]*")) {
            throw new IllegalArgumentException("<ZoneMergeRegistry> 表名必须全小写下划线：'" + tableName
                    + "'（云 RDS 的大小写敏感实例会把 C_ZoneCounter 与 c_zonecounter 当成两张表；"
                    + "首尾空白同样不允许）");
        }
        return tableName;
    }

    @Override
    public String toString() {
        return "ZoneMergeRegistry[tables=" + participants.keySet() + ", sealed=" + sealed + ']';
    }
}
