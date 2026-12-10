package com.zyd.game.gameserver.id;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.ResultSetConvertor;

/**
 * <b>加权多段发号器</b>：同一个名字下有多段号（表 {@code IdGeneratorW}），按 {@code Weight} 随机挑一段发。
 *
 * <h2>为什么需要「多段 + 权重」</h2>
 * 用户 id 是按区服分段的（{@code user4zone18} 之类）：每段有独立的上下界与步长，
 * 权重决定「这个区服的号更多落在哪一段」。单段发号器做不到这点。
 *
 * <h2>与单段发号器相同的两条约定</h2>
 * <ul>
 *   <li><b>条件更新（CAS）占号</b>，不用 {@code SELECT ... FOR UPDATE}（游戏服不开显式事务）；</li>
 *   <li><b>崩进程只浪费号、不发重号</b>：内存里的批次已经从库里划走了。</li>
 * </ul>
 *
 * <h2>挑段的规则</h2>
 * 每次发号在「还有余量的段」里按权重随机挑一段；被挑中的段若内存批次为空，就为它划一段
 * （{@code Step} 个号）。<b>余量包含两部分</b>：库里还剩多少 + 内存批次还剩多少 ——
 * 只看库里会让「已经划到内存的号」被当成不可用，导致过早报「号段用尽」。
 *
 * <p><b>并发</b>：{@link ReentrantLock} 保护批次与段列表；跨进程靠 CAS。
 */
public final class DbWeightedIdGenerator implements IdGenerator {

    private static final String SELECT_ALL =
            "SELECT `InitId`, `MaxId`, `Step`, `Weight`, `NextId` FROM `idgeneratorw` WHERE `Name` = ?";

    private static final String UPDATE =
            "UPDATE `idgeneratorw` SET `NextId` = `NextId` + ? "
                    + "WHERE `Name` = ? AND `InitId` = ? AND `MaxId` = ? AND `NextId` = ?";

    private static final int MAX_CAS_ATTEMPTS = 16;

    private static final ResultSetConvertor<Range> ROW_MAPPER = new ResultSetConvertor<Range>() {
        @Override
        public Range convert(ResultSet rs) throws SQLException {
            return new Range(rs.getLong("InitId"), rs.getLong("MaxId"),
                    rs.getLong("Step"), rs.getFloat("Weight"), rs.getLong("NextId"));
        }
    };

    private final Db db;

    private final String name;

    private final ReentrantLock lock = new ReentrantLock();

    private List<Range> ranges = new ArrayList<Range>();

    /**
     * 显式注入发号表所在的库。
     *
     * <p><b>为什么没有「从 DbManager 取资源库」的默认构造</b>：那会把「连哪个库」藏进
     * 构造函数，调用点看不出依赖，用例也没法在不拉起全局状态的情况下构造。
     * 生产由 {@code IdGeneratorProvider} 传 {@code () -> DbManager...RESOURCE}，
     * 用例传假实现。
     *
     * @param name 生成器名（表里的一行，可对应多段号）
     * @param db   发号表所在的库
     */
    public DbWeightedIdGenerator(String name, Db db) {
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
            throw new IllegalArgumentException("<DbWeightedIdGenerator> num 必须 > 0，实际 " + num
                    + "（name=" + name + "）");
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
        if (ranges.isEmpty()) {
            reloadRanges();
        }
        Range chosen = pickByWeight();
        if (chosen == null) {
            // 内存里的余量都空了，回库里看一次（可能有段还有余量、也可能真的用尽）
            reloadRanges();
            chosen = pickByWeight();
        }
        if (chosen == null) {
            throw new IllegalStateException("<DbWeightedIdGenerator> 号段已用尽：name=" + name
                    + "（表 IdGeneratorW 里所有段的 NextId 都超过 MaxId）");
        }
        if (chosen.remain == 0) {
            refill(chosen);
        }
        long id = chosen.next;
        chosen.next++;
        chosen.remain--;
        chosen.dbRemain = Math.max(0, chosen.dbRemain - 1);
        return id;
    }

    /** 在「还有余量（库里 + 内存）」的段里按权重挑一段；都没有返回 {@code null}。 */
    private Range pickByWeight() {
        float total = 0;
        for (Range range : ranges) {
            if (range.totalRemain() > 0) {
                total += range.weight;
            }
        }
        if (total <= 0) {
            return null;
        }
        float r = ThreadLocalRandom.current().nextFloat() * total;
        Range last = null;
        for (Range range : ranges) {
            if (range.totalRemain() <= 0) {
                continue;
            }
            last = range;
            if (r < range.weight) {
                return range;
            }
            r -= range.weight;
        }
        // 浮点累加可能差一点点，兜底取最后一个可用段（与「按权重轮盘」的语义一致）
        return last;
    }

    /** 从库里重新读所有段（保留已有的内存批次，只更新库里的余量）。 */
    private void reloadRanges() {
        List<Range> fresh = db().executeQueryObjectList(SELECT_ALL, new Object[]{name}, ROW_MAPPER);
        if (fresh.isEmpty()) {
            throw new IllegalStateException("<DbWeightedIdGenerator> 表 IdGeneratorW 里没有这一行：name=" + name
                    + "（先按 db/ 的建表脚本插入配置行）");
        }
        // 把已有批次搬过去：段是按 (InitId, MaxId) 唯一标识的
        for (Range range : fresh) {
            for (Range old : ranges) {
                if (old.initId == range.initId && old.maxId == range.maxId) {
                    range.next = old.next;
                    range.remain = old.remain;
                    break;
                }
            }
            range.dbRemain = Math.max(0, range.maxId - range.nextId + 1);
        }
        this.ranges = fresh;
    }

    /** 为某一段划号（CAS）。 */
    private void refill(Range range) {
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            List<Range> fresh = db().executeQueryObjectList(SELECT_ALL, new Object[]{name}, ROW_MAPPER);
            Range current = null;
            for (Range candidate : fresh) {
                if (candidate.initId == range.initId && candidate.maxId == range.maxId) {
                    current = candidate;
                    break;
                }
            }
            if (current == null) {
                throw new IllegalStateException("<DbWeightedIdGenerator> 段消失了：name=" + name
                        + " initId=" + range.initId + " maxId=" + range.maxId
                        + "（有人在运行时改了 IdGeneratorW）");
            }
            if (current.step <= 0) {
                throw new IllegalStateException("<DbWeightedIdGenerator> Step 必须 > 0：name=" + name
                        + " initId=" + range.initId + " step=" + current.step);
            }
            long available = current.maxId - current.nextId + 1;
            if (available <= 0) {
                range.dbRemain = 0;
                return;
            }
            long batch = Math.min(available, current.step);
            int affected = db().executeCommand(UPDATE,
                    new Object[]{batch, name, range.initId, range.maxId, current.nextId});
            if (affected == 1) {
                range.next = current.nextId;
                range.remain = batch;
                range.dbRemain = Math.max(0, available - batch);
                return;
            }
        }
        throw new IllegalStateException("<DbWeightedIdGenerator> 连续 " + MAX_CAS_ATTEMPTS
                + " 次抢占号段失败（name=" + name + " initId=" + range.initId + "）");
    }

    private Db db() {
        return db;
    }

    /** 一段号：库里的配置 + 内存批次。 */
    private static final class Range {

        final long initId;

        final long maxId;

        final long step;

        final float weight;

        final long nextId;

        /** 库里还剩多少（上次读到的值减去已划走的）。 */
        long dbRemain;

        /** 内存批次起点。 */
        long next;

        /** 内存批次剩余个数。 */
        long remain;

        Range(long initId, long maxId, long step, float weight, long nextId) {
            this.initId = initId;
            this.maxId = maxId;
            this.step = step;
            this.weight = weight;
            this.nextId = nextId;
        }

        long totalRemain() {
            return remain + dbRemain;
        }
    }
}
