package com.zyd.game.gameserver.id;

/**
 * <b>ID 生成器端口</b>：发号，不关心号从哪来（数据库 / 内存 / 其它）。
 *
 * <h2>为什么要一次发多个</h2>
 * {@link #nextIds(int)} 是主入口：批量发号可以一次向数据库要一批（按 {@code Step} 取整），
 * 之后从内存发，减少数据库往返。{@link #nextId()} 只是 {@code nextIds(1)[0]}。
 *
 * <h2>号必须唯一且单调</h2>
 * 调用方拿它当主键（账号 id、用户 id），所以<b>不能发重号</b>。实现靠
 * 「条件更新（CAS）+ 内存批次」保证：一次只把「已经写进库的那一段」发给内存，
 * 崩进程最多浪费一段（有空洞、不会重复）。
 *
 * <p><b>并发</b>：实现必须可跨线程共享，且 {@code nextId} 的并发调用不能发重号。
 */
public interface IdGenerator {

    /** 生成器名（对应库里的配置行，日志与排查用）。 */
    String getName();

    /** 发一个号。 */
    long nextId();

    /** 发 {@code num} 个号；{@code num <= 0} 抛 {@link IllegalArgumentException}。 */
    long[] nextIds(int num);
}
