package com.zyd.game.sql.console;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>最近几次执行里「可以导出什么」的索引</b>（内存，按插入顺序淘汰）。
 *
 * <h2>为什么只记 SQL，不记结果</h2>
 * 导出走流式：拿到 {@code resultId} 之后<b>重新执行那条查询</b>，边读边写 CSV，
 * 内存里不保留结果集。所以这里只需要「哪个连接、哪条语句、它是不是查询」这三件事 ——
 * 一次执行占几十字节，保留最近 20 次也不会随结果大小增长（旧实现保留完整结果，
 * 1 万行宽表 × 20 次 ≈ 760 MB，那才是真正会 OOM 的地方）。
 *
 * <h2>为什么不能拿结果快照导出</h2>
 * 快照只有页面预览取回的那部分（{@code --max-rows} 行），拿它导出等于「导出被截断的数据」；
 * 而重新执行能拿到全部行。代价是导出的是<b>导出那一刻</b>的数据，非确定性查询可能两次结果不同 ——
 * 页面上写明了「会重新执行该查询」。
 *
 * <h2>写语句不提供导出</h2>
 * 记录里带 {@code query} 标记：{@code UPDATE}/{@code DELETE} 之类的重放会第二次改数据，
 * 所以导出接口只接受当初执行时就是查询的语句。
 *
 * <p><b>并发</b>：一把 {@link ReentrantLock}；{@link StatementInfo} 不可变。
 */
public final class ResultIndex {

    /** 保留的最近执行次数。 */
    public static final int MAX_RESULTS = 20;

    /** 一条语句的导出信息。 */
    public record StatementInfo(String profileId, String sql, boolean query) {
    }

    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<String, List<StatementInfo>> entries =
            new LinkedHashMap<String, List<StatementInfo>>();

    /** 记下一次执行里的全部语句，超过上限时淘汰最旧的执行。 */
    public void put(String resultId, String profileId, List<StatementResult> statements) {
        List<StatementInfo> infos = new ArrayList<StatementInfo>(statements.size());
        for (StatementResult statement : statements) {
            infos.add(new StatementInfo(profileId, statement.sql(), statement.isQuery()));
        }
        lock.lock();
        try {
            entries.put(resultId, infos);
            while (entries.size() > MAX_RESULTS) {
                Iterator<Map.Entry<String, List<StatementInfo>>> iterator = entries.entrySet().iterator();
                if (!iterator.hasNext()) {
                    break;
                }
                iterator.next();
                iterator.remove();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 取某次执行里的第 {@code index} 个语句。
     *
     * @throws IllegalArgumentException 编号过期，或序号不存在
     */
    public StatementInfo get(String resultId, int index) {
        lock.lock();
        try {
            List<StatementInfo> statements = entries.get(resultId);
            if (statements == null) {
                throw new IllegalArgumentException("这次执行的信息已过期（只保留最近 " + MAX_RESULTS
                        + " 次执行），请重新执行后再导出");
            }
            if (index < 0 || index >= statements.size()) {
                throw new IllegalArgumentException("没有第 " + index + " 个结果（本次共 "
                        + statements.size() + " 个）");
            }
            return statements.get(index);
        } finally {
            lock.unlock();
        }
    }

    /** 当前保留的条数（用例断言用）。 */
    int size() {
        lock.lock();
        try {
            return entries.size();
        } finally {
            lock.unlock();
        }
    }
}
