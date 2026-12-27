package com.zyd.game.misc.warzone.lease;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * 文件版归属迁移审计（JSONL 只追加；M1 零 DDL，避免为一列审计再加表）。
 *
 * <p>{@code {root}/placement-audit.jsonl} 每行一条 {@link PlacementAuditEntry}；
 * 控制面与 CLI 可以指向同一个文件（同一主机本地卷），也可以各自一份。
 */
public final class FilePlacementAuditLog implements PlacementAuditLog {

    private final Path file;

    /** 互斥路径：同一进程内控制面/CLI 并发 append 写同一 JSONL 文件串行化。 */
    private final java.util.concurrent.locks.ReentrantLock lock =
            new java.util.concurrent.locks.ReentrantLock();

    public FilePlacementAuditLog(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    @Override
    public void append(PlacementAuditEntry entry) {
        lock.lock();
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, toJson(entry) + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("写归属迁移审计失败：" + file, e);
        } finally {
            lock.unlock();
        }
    }

    static String toJson(PlacementAuditEntry e) {
        return "{\"atMs\":" + e.atMs()
                + ",\"unitId\":" + e.unitId()
                + ",\"action\":\"" + escape(e.action()) + "\""
                + ",\"fromState\":\"" + escape(e.fromState()) + "\""
                + ",\"toState\":\"" + escape(e.toState()) + "\""
                + ",\"fromOwnerNodeId\":" + e.fromOwnerNodeId()
                + ",\"toOwnerNodeId\":" + e.toOwnerNodeId()
                + ",\"fromOwnerEpoch\":" + e.fromOwnerEpoch()
                + ",\"toOwnerEpoch\":" + e.toOwnerEpoch()
                + ",\"operator\":\"" + escape(e.operator()) + "\""
                + ",\"reason\":\"" + escape(e.reason()) + "\""
                + ",\"source\":\"" + escape(e.source()) + "\"}";
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
