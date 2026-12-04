package com.zyd.game.misc.storage.append;

import java.util.List;

/**
 * <b>只追加行的批量写入口</b>：把一批行写进库。
 *
 * <h2>实现者必须保证的唯一一件事：幂等</h2>
 * 同一批行写两次，库里不能出现两条。做法是给表加唯一键（例如
 * {@code (CommandId, ItemType, DefineId)} 或主键 {@code CommandId}），
 * 写入用 {@code INSERT ... ON DUPLICATE KEY UPDATE} 或 {@code INSERT IGNORE}。
 *
 * <p>这是 outbox 自动补偿能成立的前提：回放可能重复、可能从中间某段开始，
 * 只有幂等写入才能「多写一次也没关系」。
 *
 * <p><b>并发</b>：只会被刷库线程按批调用（同一时刻一个线程），实现不必自己串行化；
 * 但一次调用里的整批行应当尽量用一条多行语句写完（批量写的目的）。
 *
 * @param <T> 行类型
 */
public interface JournalSink<T> {

    /**
     * 写一批行。
     *
     * @param batch 待写行（调用方保证非空）
     * @throws RuntimeException 写失败；行会留在日志里下一轮重试
     */
    void write(List<T> batch);
}
