package com.zyd.game.misc.storage;

import java.util.List;
import java.util.Map;

import com.zyd.game.misc.writebehind.FlushTarget;

/**
 * <b>刷库的一个步骤</b>：{@link com.zyd.game.misc.storage.snapshot.SnapshotStore} 与
 * {@link com.zyd.game.misc.storage.append.AppendOnlyJournal} 都实现它，
 * 由 {@link OrderedFlushTarget} 按顺序驱动。
 *
 * <p>为什么不直接实现 {@link FlushTarget}：一个模块往往有多个步骤（快照 + 若干日志），
 * 而 {@code FlushTarget} 的 {@code name()}/间隔属于<b>模块</b>，不属于步骤。
 * 把两者分开之后，步骤只回答「还有多少、怎么刷、怎么兜底」，
 * 顺序与模块身份由组合根决定。
 *
 * <p><b>失败语义</b>：{@link #flush()} 抛异常时，<b>没写成功的条目必须留在步骤自己手里</b>
 * （下一轮还能刷到），否则「重试」只是句空话。
 */
public interface FlushStep {

    /** 待落库的条目数（O(1)，会被状态上报按秒调用）。 */
    int pendingCount();

    /**
     * 刷一次。
     *
     * @return 本次写掉多少
     * @throws RuntimeException 没刷成功；条目必须保留
     */
    FlushTarget.FlushOutcome flush();

    /**
     * 待落库内容的可重放快照（关服兜底用）。
     *
     * @return 空列表 = 没有待落库内容
     */
    List<Map<String, Object>> snapshotPending();

    /**
     * 把快照放回待落库（启动补写用）。
     *
     * @param entries 快照条目
     * @return 实际放回的条数
     */
    int restorePending(List<Map<String, Object>> entries);
}
