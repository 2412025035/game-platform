package com.zyd.game.gm.audit;

/**
 * 审计写入出口。
 *
 * <p><b>为什么是接口</b>：过滤链只应该知道「记一条」，不应该知道它写进 MySQL 还是别处。
 * 这也让过滤链的行为（分类、截断、失败政策）能在没有数据库的机器上被测到 ——
 * 用真库测过滤链，最后会变成「没装库的机器上跑不了用例」。
 *
 * <p><b>实现方必须遵守</b>：{@link #append} 要么成功写入，要么抛异常。
 * <b>不允许静默忽略</b> —— 过滤链会把异常记成 WARN，那是缺口的位置；
 * 如果实现自己吞掉，缺口就完全不可见了。
 *
 * <p><b>并发</b>：会被请求线程并发调用，实现必须线程安全（无共享可变状态，或自带同步）。
 */
public interface AuditStore {

    /**
     * 写入一条审计记录。
     *
     * @param entry 记录，不为 {@code null}
     * @throws RuntimeException 写入失败；调用方（过滤链）会记录 WARN 但不改变响应
     */
    void append(AuditEntry entry);
}
