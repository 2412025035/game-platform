package com.zyd.game.sql.console;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>执行历史的本地存储</b>：一个 JSON 文件（默认 {@code ~/.zyd-sql-console/history.json}），
 * 最多保留 {@link #MAX_ENTRIES} 条，最新的在前。
 *
 * <h2>为什么整份重写而不是追加</h2>
 * 追加（JSONL）在「保留最近 N 条」时需要定期截断，而截断要读回全部内容；
 * 本工具的历史量级是几百条、每条几 KB，整份重写最简单，也不会出现半行损坏。
 *
 * <h2>并发</h2>
 * 所有公开方法在同一把 {@link ReentrantLock} 下读写；{@link #list()} 返回副本。
 */
public final class HistoryStore {

    /** 保留条数上限。超过后丢弃最旧的。 */
    public static final int MAX_ENTRIES = 300;

    private static final Type LIST_TYPE = new TypeToken<List<HistoryEntry>>() {
    }.getType();

    private final Path file;
    private final Gson gson = new Gson();
    private final ReentrantLock lock = new ReentrantLock();
    private final List<HistoryEntry> entries = new ArrayList<HistoryEntry>();
    private boolean loaded;

    public HistoryStore(Path file) {
        this.file = file.toAbsolutePath().normalize();
    }

    /** 历史文件位置（启动日志与排障用）。 */
    public Path file() {
        return file;
    }

    /** 最近的历史，最新的在前。 */
    public List<HistoryEntry> list() {
        lock.lock();
        try {
            loadIfNeeded();
            List<HistoryEntry> copies = new ArrayList<HistoryEntry>(entries.size());
            for (HistoryEntry entry : entries) {
                copies.add(copyOf(entry));
            }
            return copies;
        } finally {
            lock.unlock();
        }
    }

    /** 追加一条（插入到最前），超过上限时丢弃最旧的，然后落盘。 */
    public void add(HistoryEntry entry) {
        if (entry == null) {
            return;
        }
        lock.lock();
        try {
            loadIfNeeded();
            entries.add(0, copyOf(entry));
            while (entries.size() > MAX_ENTRIES) {
                entries.remove(entries.size() - 1);
            }
            persist();
        } finally {
            lock.unlock();
        }
    }

    /** 清空（同时删掉文件内容，保留文件本身）。 */
    public void clear() {
        lock.lock();
        try {
            loadIfNeeded();
            entries.clear();
            persist();
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ 内部

    private void loadIfNeeded() {
        if (loaded) {
            return;
        }
        loaded = true;
        if (!Files.exists(file)) {
            return;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return;
            }
            List<HistoryEntry> parsed = gson.fromJson(text, LIST_TYPE);
            if (parsed != null) {
                for (HistoryEntry entry : parsed) {
                    if (entry != null && entries.size() < MAX_ENTRIES) {
                        entries.add(entry);
                    }
                }
            }
        } catch (JsonSyntaxException e) {
            // 历史损坏不该挡住「执行 SQL」：把坏文件挪开、从空历史开始，并在返回的空列表里
            // 让人看不出问题之前先落一条显式记录（见 renameCorrupt）。
            renameCorrupt();
        } catch (IOException e) {
            throw new UncheckedIOException("读不了历史文件：" + file, e);
        }
    }

    /**
     * 历史文件损坏时的处置：改名为 {@code history.json.corrupt-<时间戳>} 并继续。
     *
     * <p>为什么不像 {@link ProfileStore} 那样直接抛：历史是「回看」用的，坏了不影响执行 SQL；
     * 而连接配置坏了必须报出来（否则会以为配置丢了）。文件保留在原目录，便于人工检查。
     */
    private void renameCorrupt() {
        try {
            Path target = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis());
            Files.move(file, target);
            System.err.println("历史文件损坏，已改名为：" + target);
        } catch (IOException e) {
            System.err.println("历史文件损坏且改不了名：" + file + "：" + e.getMessage());
        }
    }

    private void persist() {
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, gson.toJson(entries, LIST_TYPE), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("写不了历史文件：" + file, e);
        }
    }

    private static HistoryEntry copyOf(HistoryEntry source) {
        HistoryEntry copy = new HistoryEntry();
        copy.setAt(source.getAt());
        copy.setProfileId(source.getProfileId());
        copy.setProfileName(source.getProfileName());
        copy.setDatabase(source.getDatabase());
        String sql = source.getSql();
        if (sql != null && sql.length() > HistoryEntry.MAX_SQL_CHARS) {
            sql = sql.substring(0, HistoryEntry.MAX_SQL_CHARS) + "\n-- （历史里只保留前 "
                    + HistoryEntry.MAX_SQL_CHARS + " 字符）";
        }
        copy.setSql(sql);
        copy.setElapsedMs(source.getElapsedMs());
        copy.setOk(source.isOk());
        copy.setSummary(source.getSummary());
        copy.setError(source.getError());
        return copy;
    }

}
