package com.zyd.game.gm.canary;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * 灰度回滚审计流水（按行追加 JSON，口径与 {@code AssetReleaseStore} 的发布流水一致）。
 *
 * <p>资产维度的回滚由 {@code AssetReleaseStore.promote} 写 {@code release-journal.jsonl}；
 * 登录维度的回滚没有资产清单可写，因此单独记在这里，保证「不允许无审计的静默切换」。
 */
public final class CanaryRollbackJournal {

    public static final String FILE = "canary-rollback-journal.jsonl";

    private final Path root;

    public CanaryRollbackJournal(Path root) {
        if (root == null) {
            throw new IllegalArgumentException("root 不能为空");
        }
        this.root = root;
    }

    public Path root() {
        return root;
    }

    public Path file() {
        return root.resolve(FILE);
    }

    /** 追加一条回滚流水。 */
    public void append(Entry entry) throws IOException {
        JsonObject json = new JsonObject();
        json.addProperty("atMs", entry.atMs());
        json.addProperty("operator", entry.operator());
        json.addProperty("dimension", entry.dimension());
        json.addProperty("target", entry.target());
        json.addProperty("action", entry.action());
        json.addProperty("reason", entry.reason());
        json.addProperty("ok", entry.ok());
        json.addProperty("result", entry.result());
        Files.createDirectories(root);
        Files.writeString(file(), json + System.lineSeparator(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** 最近的回滚流水（新的在前，最多 limit 条）。 */
    public List<Entry> recent(int limit) throws IOException {
        if (!Files.isRegularFile(file())) {
            return List.of();
        }
        List<String> lines = Files.readAllLines(file(), StandardCharsets.UTF_8);
        List<Entry> result = new ArrayList<>();
        for (int i = lines.size() - 1; i >= 0 && result.size() < Math.max(1, limit); i--) {
            String line = lines.get(i).trim();
            if (line.isEmpty()) {
                continue;
            }
            JsonObject json = JsonParser.parseString(line).getAsJsonObject();
            result.add(new Entry(json.get("atMs").getAsLong(), json.get("operator").getAsString(),
                    json.get("dimension").getAsString(), json.get("target").getAsString(),
                    json.get("action").getAsString(), json.get("reason").getAsString(),
                    json.get("ok").getAsBoolean(), json.get("result").getAsString()));
        }
        return result;
    }

    /** 一条回滚流水。 */
    public record Entry(long atMs, String operator, String dimension, String target, String action,
                        String reason, boolean ok, String result) {
    }
}
