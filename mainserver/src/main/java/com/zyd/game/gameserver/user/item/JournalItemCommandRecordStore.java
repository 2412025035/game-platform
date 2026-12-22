package com.zyd.game.gameserver.user.item;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import com.zyd.game.misc.storage.append.AppendOnlyJournal;

/**
 * <b>命令记录的日志版实现</b>：判重读「内存 + 库」，记录写「追加日志」。
 *
 * <h2>判重为什么不能只查库</h2>
 * 记录是异步落库的。一条刚执行完、还在队列里的命令，如果重试只查库，会查不到 →
 * 再发一次。所以内存里保留「还没落库的命令 id」，命中就不用查库；未命中才查库
 * （覆盖重启前的命令）。
 *
 * <h2>内存什么时候清</h2>
 * 交给日志的 {@code onFlushed} 回调：一批记录写进库之后，对应的 id 就可以从内存丢掉
 * （之后的重试会查到库）。这样内存里只留「未落库」的那部分，
 * 它的上限由队列与 outbox 的容量决定，不需要另做淘汰。
 *
 * <h2>同键不同载荷</h2>
 * 内存命中时比对载荷摘要；不同就抛 {@link ItemCommandConflictException} ——
 * 同一条命令身份被换内容复用是真缺陷（历史命令的资产结果会被另一份意图顶替）。
 *
 * <p><b>并发</b>：{@link #find} 可来自任意线程；{@link #save} 必须在该用户的串行上下文里。
 */
public final class JournalItemCommandRecordStore implements ItemCommandRecordStore {

    private final AppendOnlyJournal<CommandRow> journal;

    private final ItemCommandRecordStore reader;

    /** 还没落库的命令记录：{@code commandId → Record}。 */
    private final ConcurrentHashMap<String, Record> recent = new ConcurrentHashMap<>();

    /**
     * @param journal 追加日志（负责写库与重试）
     * @param reader  库里的读口（判重未命中时用它；生产传 {@link JdbcItemCommandRecordStore}）
     */
    public JournalItemCommandRecordStore(AppendOnlyJournal<CommandRow> journal,
                                         ItemCommandRecordStore reader) {
        this.journal = Objects.requireNonNull(journal, "journal 不能为 null");
        this.reader = Objects.requireNonNull(reader, "reader 不能为 null");
        // 落库成功即从内存丢掉：之后的重试会查到库，不需要再占内存。
        journal.onFlushed(rows -> rows.forEach(row -> recent.remove(row.commandId())));
    }

    @Override
    public Optional<Record> find(long userId, String commandId) {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        Record buffered = recent.get(commandId);
        if (buffered != null) {
            // 同一条 commandId 只可能属于一个用户（命令身份含目标用户）；
            // 用户对不上说明调用方拿错了 id，不能当成「做过」返回。
            return buffered.userId() == userId ? Optional.of(buffered) : Optional.empty();
        }
        return reader.find(userId, commandId);
    }

    @Override
    public void save(Record record) {
        Objects.requireNonNull(record, "record 不能为 null");
        Record existing = recent.putIfAbsent(record.commandId(), record);
        if (existing != null) {
            if (!existing.payloadDigest().equals(record.payloadDigest())) {
                throw new ItemCommandConflictException(record.commandId(),
                        "同一个 commandId「" + record.commandId() + "」在待落库记录里已有不同载荷："
                                + "命令身份不能被复用，换一个 commandId 重新提交");
            }
            // 已经排过队：重复 save 不再入队（入队也不会重复记账，但会白占队列）。
            return;
        }
        journal.append(new CommandRow(record.commandId(), record.userId(), record.payloadDigest(),
                record.result(), record.createdAtMs(), record.operator(), record.reason()));
    }

    @Override
    public void saveAll(List<Record> records) {
        if (records == null) {
            return;
        }
        for (Record record : records) {
            save(record);
        }
    }

    /** 还没落库的命令记录数（观测用）。 */
    public int recentCount() {
        return recent.size();
    }
}
