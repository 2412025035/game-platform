package com.zyd.game.gm.release;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * 发布状态与审计流水的本地持久化（无数据库）。
 *
 * <h2>文件约定</h2>
 * <pre>
 * {root}/releases.json       全部 Release 当前状态（JSON 数组，原子整文件替换）
 * {root}/release-audit.jsonl 发布审计流水（按行追加 JSON，只增不改）
 * </pre>
 *
 * <p><b>为什么用文件而不是进程内存</b>：M3 §4.1 要求「重启后可续跑或安全中止；不把状态藏在进程内存」。
 * 当前 M1 控制面服务（独立库表 {@code release_state} / {@code release_audit}）尚未落地，
 * GM 先以本地持久卷承载同一份记录；字段与表结构一一对应，后续迁到控制面库时不需要改状态机。
 *
 * <p><b>写安全</b>：状态文件先写临时文件再原子移动，避免读到半份 JSON；
 * 审计流水只追加。同一 JVM 内方法串行化（{@code synchronized}）。
 */
public final class FileReleaseStore {

    public static final String RELEASES_FILE = "releases.json";

    public static final String AUDIT_FILE = "release-audit.jsonl";

    private static final Gson PRETTY = new GsonBuilder().setPrettyPrinting().create();

    private static final Gson COMPACT = new Gson();

    private static final java.lang.reflect.Type RELEASE_LIST_TYPE =
            new TypeToken<List<ReleaseRecord>>() { }.getType();

    private final Path root;

    /** 互斥路径：状态文件读写 / 审计追加都在同一把显式锁内串行化（禁用监视器锁关键字）。 */
    private final java.util.concurrent.locks.ReentrantLock lock =
            new java.util.concurrent.locks.ReentrantLock();

    public FileReleaseStore(Path root) {
        this.root = root;
    }

    public Path root() {
        return root;
    }

    /** 全部发布记录（按 id 升序；不存在时返回空列表）。 */
    public List<ReleaseRecord> list() throws IOException {
        lock.lock();
        try {
            Path file = root.resolve(RELEASES_FILE);
            if (!Files.isRegularFile(file)) {
                return List.of();
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return List.of();
            }
            List<ReleaseRecord> parsed = COMPACT.fromJson(text, RELEASE_LIST_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } finally {
            lock.unlock();
        }
    }

    public Optional<ReleaseRecord> find(long id) throws IOException {
        lock.lock();
        try {
            for (ReleaseRecord record : list()) {
                if (record.id() == id) {
                    return Optional.of(record);
                }
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    /** 下一个发布 id：现有最大 id + 1（从 1 开始）。 */
    public long nextId() throws IOException {
        lock.lock();
        try {
            long max = 0;
            for (ReleaseRecord record : list()) {
                max = Math.max(max, record.id());
            }
            return max + 1;
        } finally {
            lock.unlock();
        }
    }

    /** 保存（新增或按 id 覆盖）并返回保存后的记录。 */
    public ReleaseRecord save(ReleaseRecord record) throws IOException {
        lock.lock();
        try {
            List<ReleaseRecord> all = new ArrayList<>(list());
            boolean replaced = false;
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).id() == record.id()) {
                    all.set(i, record);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                all.add(record);
            }
            Files.createDirectories(root);
            Path target = root.resolve(RELEASES_FILE);
            Path tmp = Files.createTempFile(root, ".releases-", ".tmp");
            Files.writeString(tmp, PRETTY.toJson(all), StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return record;
        } finally {
            lock.unlock();
        }
    }

    /** 追加一条审计流水。 */
    public void appendAudit(ReleaseAuditEntry entry) throws IOException {
        lock.lock();
        try {
            Files.createDirectories(root);
            Files.writeString(root.resolve(AUDIT_FILE), COMPACT.toJson(entry) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 某次发布的审计流水（时间顺序：旧在前），最多返回最近 {@code limit} 条。
     */
    public List<ReleaseAuditEntry> audit(long releaseId, int limit) throws IOException {
        lock.lock();
        try {
            Path file = root.resolve(AUDIT_FILE);
            if (!Files.isRegularFile(file)) {
                return List.of();
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<ReleaseAuditEntry> matched = new ArrayList<>();
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                ReleaseAuditEntry entry = COMPACT.fromJson(trimmed, ReleaseAuditEntry.class);
                if (entry != null && entry.releaseId() == releaseId) {
                    matched.add(entry);
                }
            }
            int max = Math.max(1, limit);
            if (matched.size() <= max) {
                return List.copyOf(matched);
            }
            return List.copyOf(matched.subList(matched.size() - max, matched.size()));
        } finally {
            lock.unlock();
        }
    }
}
