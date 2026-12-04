package com.zyd.game.misc.storage;

/**
 * <b>仓储实现的自检</b>：它拿到的表必须按声明的模式被使用。
 *
 * <p>典型误用是「表登记成 SNAPSHOT，却有人给它写了直连 JDBC 的写入类」，
 * 或「表登记成 IMMEDIATE，却被接进了快照缓存」。这类错误编译期看不出来，
 * 运行期只表现为数据莫名回退，所以由实现类在构造时调用本类自检。
 *
 * <p><b>为什么是构造期而不是用例期</b>：构造期抛在启动链上，部署方立刻看到
 * 「哪张表、期望什么、实际什么」；等到用例期才发现，意味着已经跑起来过。
 *
 * <p><b>并发</b>：只读登记表，无状态。
 */
public final class WriteModeGuard {

    private WriteModeGuard() {
    }

    /**
     * 要求某张表按给定模式使用。
     *
     * @param table    表名
     * @param expected 该实现要求的模式
     * @throws IllegalStateException 没登记，或登记的模式不符
     */
    public static void require(String table, WriteMode expected) {
        TableWritePolicy policy = TableWritePolicy.of(table);
        if (policy.mode() != expected) {
            throw new IllegalStateException("表「" + table + "」登记为 " + policy.mode()
                    + "，但这个实现要求 " + expected + "："
                    + "模式是表的属性，不能由某个实现单方面改变（理由：" + policy.reason() + "）");
        }
    }

    /**
     * 要求某张表按给定语义使用。
     *
     * @param table    表名
     * @param expected 该实现要求的语义
     * @throws IllegalStateException 没登记，或登记的语义不符
     */
    public static void requireSemantics(String table, WriteSemantics expected) {
        TableWritePolicy policy = TableWritePolicy.of(table);
        if (policy.semantics() != expected) {
            throw new IllegalStateException("表「" + table + "」登记为 " + policy.semantics()
                    + "，但这个实现要求 " + expected + "（理由：" + policy.reason() + "）");
        }
    }
}
