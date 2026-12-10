package com.zyd.game.gameserver.id;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.ResultSetConvertor;

/**
 * <b>单段发号器</b>：一行配置（表 {@code IdGenerator}）对应一个号段，按 {@code Step} 批发。
 *
 * <h2>表结构</h2>
 * <pre>
 * CREATE TABLE `IdGenerator`(
 *   `Name` varchar(100) NOT NULL, `InitId` bigint unsigned NOT NULL,
 *   `MaxId` bigint unsigned NOT NULL, `Step` bigint unsigned NOT NULL,
 *   `NextId` bigint unsigned NOT NULL, `Description` varchar(100) NOT NULL,
 *   PRIMARY KEY (`Name`))
 * </pre>
 *
 * <h2>为什么用条件更新（CAS）而不是 {@code SELECT ... FOR UPDATE}</h2>
 * 发号必须原子，而游戏服按约定<b>不开显式事务</b>（见仓库规则 §八）。做法是：
 * <ol>
 *   <li>读 {@code NextId}（不加锁）；</li>
 *   <li>{@code UPDATE IdGenerator SET NextId = NextId + <批> WHERE Name = ? AND NextId = <刚读到的>}；</li>
 *   <li>影响行数 1 = 这段号归我；0 = 别人先改了，重读重试。</li>
 * </ol>
 * 单条语句完成「占号」，不需要行锁也不持锁到事务结束。冲突时重试有上限，
 * 超限抛异常而不是死循环 —— 静默卡住比报错难查。
 *
 * <h2>进程崩了会怎样</h2>
 * 内存里已发出去但没用完的那一段会作废（数据库已经把它们划走了），
 * 表现为<b>号有空洞</b>，不会重复。这是刻意接受的代价：为「不浪费号」引入两阶段确认
 * 会把发号变成分布式事务。
 *
 * <p><b>并发</b>：{@link ReentrantLock} 保护内存批次；跨进程靠上面的 CAS。
 */
public final class DbIdGenerator implements IdGenerator {

    private static final String SELECT =
            "SELECT `NextId`, `MaxId`, `Step` FROM `idgenerator` WHERE `Name` = ?";

    private static final String UPDATE =
            "UPDATE `idgenerator` SET `NextId` = `NextId` + ? WHERE `Name` = ? AND `NextId` = ?";

    /** CAS 冲突重试上限：并发发号时几轮就能成功，超过说明有人在长时间占着这一行。 */
    private static final int MAX_CAS_ATTEMPTS = 16;

    private static final ResultSetConvertor<Row> ROW_MAPPER = new ResultSetConvertor<Row>() {
        @Override
        public Row convert(ResultSet rs) throws SQLException {
            return new Row(rs.getLong("NextId"), rs.getLong("MaxId"), rs.getLong("Step"));
        }
    };

    private final Db db;

    private final String name;

    private final ReentrantLock lock = new ReentrantLock();

    /** 内存批次：{@code [next, next + remain)} 已从库里划走，可以直接发。 */
    private long next;

    private long remain;

    /**
     * 显式注入发号表所在的库。
     *
     * <p><b>为什么没有「从 DbManager 取资源库」的默认构造</b>：那会把「连哪个库」藏进
     * 构造函数，调用点看不出依赖，用例也没法在不拉起全局状态的情况下构造。
     * 生产由 {@code IdGeneratorProvider} 传 {@code () -> DbManager...RESOURCE}，
     * 用例传假实现。
     *
     * @param name 生成器名（表里的一行）
     * @param db   发号表所在的库
     */
    public DbIdGenerator(String name, Db db) {
        this.name = Objects.requireNonNull(name, "name");
        this.db = Objects.requireNonNull(db, "db");
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public long nextId() {
        return nextIds(1)[0];
    }

    @Override
    public long[] nextIds(int num) {
        if (num <= 0) {
            throw new IllegalArgumentException("<DbIdGenerator> num 必须 > 0，实际 " + num + "（name=" + name + "）");
        }
        lock.lock();
        try {
            long[] result = new long[num];
            for (int i = 0; i < num; i++) {
                result[i] = takeOne();
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    private long takeOne() {
        if (remain == 0) {
            refill();
        }
        long id = next;
        next++;
        remain--;
        return id;
    }

    /** 向库里划一段号；划到之前绝不发号（否则会发重号）。 */
    private void refill() {
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            Row row = db.executeQueryObject(SELECT, new Object[]{name}, ROW_MAPPER);
            if (row == null) {
                throw new IllegalStateException("<DbIdGenerator> 表 IdGenerator 里没有这一行：name=" + name
                        + "（先按 db/ 的建表脚本插入配置行）");
            }
            if (row.step <= 0) {
                throw new IllegalStateException("<DbIdGenerator> Step 必须 > 0：name=" + name + " step=" + row.step);
            }
            long available = row.maxId - row.nextId + 1;
            if (available <= 0) {
                throw new IllegalStateException("<DbIdGenerator> 号段已用尽：name=" + name
                        + " nextId=" + row.nextId + " maxId=" + row.maxId);
            }
            long batch = Math.min(available, row.step);
            int affected = db.executeCommand(UPDATE, new Object[]{batch, name, row.nextId});
            if (affected == 1) {
                this.next = row.nextId;
                this.remain = batch;
                return;
            }
        }
        throw new IllegalStateException("<DbIdGenerator> 连续 " + MAX_CAS_ATTEMPTS
                + " 次抢占号段失败（name=" + name + "）：这一行被长时间占用，先查是不是有进程卡在发号上");
    }

    /** 一行配置。 */
    private static final class Row {

        final long nextId;

        final long maxId;

        final long step;

        Row(long nextId, long maxId, long step) {
            this.nextId = nextId;
            this.maxId = maxId;
            this.step = step;
        }
    }
}
