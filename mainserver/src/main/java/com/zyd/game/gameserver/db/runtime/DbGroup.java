package com.zyd.game.gameserver.db.runtime;

import java.util.Collection;

/**
 * 一个库组的<b>选库入口</b>：按分片键从组里挑一个 {@link Db}。
 *
 * <p><b>定位</b>：与外部 {@code dbconnector.DbGroup} 一一对应。实现是 {@link GroupedDbGroup}，
 * 选库算法在 {@code db.group.DbSelector}（已与外部逐 id 对照）。
 *
 * <p><b>失败语义（与外部一致，调用方必须知道）</b>：
 * <ul>
 *   <li>分片键非法（{@code <= 0}、超出可用区段）→ {@link IllegalArgumentException}；</li>
 *   <li>分片键合法但库没登记 → <b>返回 {@code null}</b>。调用方要自己判空
 *       （历史代码里 {@code getDb(id)} 之后直接发 SQL 的地方不少，S4 切换时要逐个看）。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现不可变（建好之后只读），可安全共享。
 */
public interface DbGroup {

    /** 库组名（{@code LogicDbSource.GroupName}）。 */
    String getName();

    /** 按分片键选库；可能返回 {@code null}。 */
    Db getDb(long shardingId);

    /** 按分片键（必须是 {@link Number}）选库；{@code null} 或非数字抛异常。 */
    Db getDb(Object shardingObject);

    /** 默认库（分片键 1）；可能返回 {@code null}。 */
    Db getDefaultDb();

    /** 组里的全部库（<b>会触发懒建池</b>，见 {@link GroupedDbGroup#getDbs()}）。 */
    Collection<Db> getDbs();

    /** 名字匹配正则的库（{@code Pattern.matches} 语义；同样会触发懒建池）。 */
    Collection<Db> getDbs(String regexName);

    /**
     * 组里已登记的库<b>个数</b>，<b>不建池</b>。
     *
     * <p><b>为什么单独给一个计数方法</b>：连接池是按需懒建的（见 {@code DbManager}）。
     * 想打一行「这个组有几个库」的日志就调 {@link #getDbs()}，会把组里所有池都建起来 ——
     * 日志本该是零副作用的事，结果成了启动期连接数暴涨的元凶。
     *
     * <p>默认实现退回 {@code getDbs().size()}（对只读实现无害）；真正需要懒建的实现应当覆写它。
     */
    default int getDbCount() {
        return getDbs().size();
    }
}
