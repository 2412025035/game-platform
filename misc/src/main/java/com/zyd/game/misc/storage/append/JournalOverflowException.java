package com.zyd.game.misc.storage.append;

/**
 * <b>日志队列满、且没有可用的 outbox</b>：调用方必须显式决定怎么办。
 *
 * <p>为什么不在这里替调用方选「阻塞」或「丢弃」：两者语义完全不同 ——
 * 命令记录丢一条会让重试重复发放，流水丢一条只是账少一条。
 * 公共层看不到这层区别，所以把选择权（以及「配不配 outbox」）留给模块。
 *
 * <p><b>它是可见的失败</b>：不允许静默丢。真的决定丢弃时，调用方要自己计数并告警。
 */
public class JournalOverflowException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String table;

    private final int capacity;

    private final boolean outboxConfigured;

    /**
     * @param table            表名
     * @param capacity         队列容量
     * @param outboxConfigured 是否配了 outbox（配了但写失败时也会抛）
     */
    public JournalOverflowException(String table, int capacity, boolean outboxConfigured) {
        super("表「" + table + "」的追加日志队列已满（容量 " + capacity + "）："
                + (outboxConfigured
                        ? "outbox 也不可用或已到上限（检查磁盘空间与 outbox 上限配置）"
                        : "没有配置 outbox（磁盘溢出缓冲）")
                + "。调用方必须显式决定阻塞还是丢弃，不能静默丢");
        this.table = table;
        this.capacity = capacity;
        this.outboxConfigured = outboxConfigured;
    }

    public String table() {
        return table;
    }

    public int capacity() {
        return capacity;
    }

    public boolean outboxConfigured() {
        return outboxConfigured;
    }
}
