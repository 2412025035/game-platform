package com.zyd.game.gm.asset;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * 客户端资源发布目录的读写（纯文件操作，无数据库）。
 *
 * <h2>目录约定</h2>
 * <pre>
 * {root}/manifest.json                       外壳清单（shellBuildId + apps）
 * {root}/apps/{appId}/g/{group}/manifest.json 组 → buildId 指针
 * </pre>
 *
 * <h2>写操作的安全边界</h2>
 * <ul>
 *   <li>appId / group 只允许 {@code [A-Za-z0-9_.-]{1,32}}，且解析后的路径必须在 root 之内（防穿越）；</li>
 *   <li>「提升」是把源组清单**逐字节复制**到目标组，并追加一条操作流水；</li>
 *   <li>目标组已有不同内容时默认拒绝（{@code CONFLICT}），要覆盖必须显式 {@code force}；</li>
 *   <li>所有写操作先写临时文件再原子移动，避免读到半份清单。</li>
 * </ul>
 */
public final class AssetReleaseStore {

    /** 组名 / appId 的合法形态（与客户端、风控一致）。 */
    public static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]{1,32}");

    /** 操作流水的文件名（在 root 下，按行追加 JSON）。 */
    public static final String JOURNAL = "release-journal.jsonl";

    private final Path root;

    private final String defaultGroup;

    private final Clock clock;

    public AssetReleaseStore(Path root, String defaultGroup, Clock clock) {
        this.root = root;
        this.defaultGroup = defaultGroup == null || defaultGroup.isBlank()
                ? AssetReleaseProperties.DEFAULT_GROUP : defaultGroup;
        this.clock = clock;
    }

    public Path root() {
        return root;
    }

    public String defaultGroup() {
        return defaultGroup;
    }

    // ---------------------------------------------------------------- 读

    /**
     * app × group 矩阵：每个 app 每个组当前指向的 buildId。
     *
     * @return appId → (group → 清单摘要)；目录不存在时返回空 Map
     */
    public Map<String, Map<String, GroupEntry>> matrix() throws IOException {
        Map<String, Map<String, GroupEntry>> result = new TreeMap<>();
        Path apps = root.resolve("apps");
        if (!Files.isDirectory(apps)) {
            return result;
        }
        try (Stream<Path> appDirs = Files.list(apps)) {
            for (Path appDir : appDirs.filter(Files::isDirectory).toList()) {
                String appId = appDir.getFileName().toString();
                if (!NAME.matcher(appId).matches()) {
                    continue;
                }
                Path groups = appDir.resolve("g");
                if (!Files.isDirectory(groups)) {
                    continue;
                }
                Map<String, GroupEntry> byGroup = new TreeMap<>();
                try (Stream<Path> groupDirs = Files.list(groups)) {
                    for (Path groupDir : groupDirs.filter(Files::isDirectory).toList()) {
                        String group = groupDir.getFileName().toString();
                        Path manifest = groupDir.resolve("manifest.json");
                        if (!NAME.matcher(group).matches() || !Files.isRegularFile(manifest)) {
                            continue;
                        }
                        byGroup.put(group, readEntry(manifest, group));
                    }
                }
                result.put(appId, byGroup);
            }
        }
        return result;
    }

    /** 外壳清单摘要（不存在时返回 null）。 */
    public GroupEntry shell() throws IOException {
        Path manifest = root.resolve("manifest.json");
        return Files.isRegularFile(manifest) ? readEntry(manifest, defaultGroup) : null;
    }

    private static GroupEntry readEntry(Path manifest, String group) throws IOException {
        JsonObject json = JsonParser.parseString(Files.readString(manifest, StandardCharsets.UTF_8)).getAsJsonObject();
        String buildId = json.has("buildId") ? json.get("buildId").getAsString()
                : json.has("shellBuildId") ? json.get("shellBuildId").getAsString() : "";
        JsonArray files = json.has("files") && json.get("files").isJsonArray() ? json.getAsJsonArray("files") : new JsonArray();
        int count = files.size();
        long bytes = 0;
        for (JsonElement element : files) {
            if (element.isJsonObject() && element.getAsJsonObject().has("size")) {
                bytes += element.getAsJsonObject().get("size").getAsLong();
            }
        }
        String updatedAt = json.has("generatedAtMs") ? String.valueOf(json.get("generatedAtMs").getAsLong()) : null;
        return new GroupEntry(group, buildId, count, bytes, updatedAt);
    }

    // ---------------------------------------------------------------- 写

    /**
     * 把源组的清单提升为目标组（放量）或指回某个 build（回滚）。
     *
     * @param operator 操作员（来自会话）
     * @param appId    应用（{@code shell} 走外壳清单）
     * @param fromGroup 源组
     * @param toGroup  目标组
     * @param force    目标组已有不同内容时是否允许覆盖
     * @param reason   操作原因（进流水）
     * @return 操作结果
     */
    public ReleaseResult promote(String operator, String appId, String fromGroup, String toGroup,
                                 boolean force, String reason) throws IOException {
        if (!NAME.matcher(appId).matches() || !NAME.matcher(fromGroup).matches() || !NAME.matcher(toGroup).matches()) {
            return ReleaseResult.rejected(AssetReleaseReason.BAD_INPUT, "appId / 组名只允许 [A-Za-z0-9_.-]{1,32}");
        }
        // 外壳清单不分组（只有一个 manifest.json），没有可提升的组维度；与 GM 页面口径一致。
        if ("shell".equals(appId)) {
            return ReleaseResult.rejected(AssetReleaseReason.BAD_INPUT, "外壳清单不区分灰度组，不能提升");
        }
        if (fromGroup.equals(toGroup)) {
            return ReleaseResult.rejected(AssetReleaseReason.BAD_INPUT, "源组与目标组相同");
        }
        Path source = manifestPath(appId, fromGroup);
        if (source == null || !Files.isRegularFile(source)) {
            return ReleaseResult.rejected(AssetReleaseReason.SOURCE_EMPTY, "源组没有清单：" + fromGroup);
        }
        byte[] bytes = Files.readAllBytes(source);
        Path target = manifestPath(appId, toGroup);
        if (target == null) {
            return ReleaseResult.rejected(AssetReleaseReason.BAD_INPUT, "非法目标路径");
        }
        // 复制后重写 target 清单的 group 字段：文件列表与 integrity 不变，元数据与所在目录一致。
        byte[] targetBytes = rewriteGroup(bytes, toGroup);
        if (targetBytes == null) {
            return ReleaseResult.rejected(AssetReleaseReason.BAD_INPUT, "源组清单不是合法 JSON");
        }
        if (Files.isRegularFile(target)) {
            byte[] existing = Files.readAllBytes(target);
            // 按 buildId 判等而不是字节：清单里带 group 字段，同一版本复制到不同组字节必然不同。
            if (readBuildId(existing).equals(readBuildId(targetBytes))) {
                return ReleaseResult.rejected(AssetReleaseReason.UNCHANGED, "目标组已经是这个版本");
            }
            if (!force) {
                return ReleaseResult.rejected(AssetReleaseReason.CONFLICT,
                        "目标组已有不同版本；确认要覆盖请带 force");
            }
        }
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), ".manifest-", ".tmp");
        Files.write(tmp, targetBytes);
        Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        JournalEntry entry = new JournalEntry(clock.millis(), operator, appId, fromGroup, toGroup,
                readBuildId(targetBytes), force, reason == null ? "" : reason);
        appendJournal(entry);
        return ReleaseResult.done(entry);
    }

    /**
     * 把清单里的 {@code group} 改为目标组；只改元数据，{@code files} 与 integrity 原样保留。
     *
     * @return 重写后的字节；源清单不是 JSON 对象或没有 buildId 时返回 null
     */
    private static byte[] rewriteGroup(byte[] bytes, String toGroup) {
        try {
            JsonObject json = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!json.has("buildId")) {
                return null;
            }
            json.addProperty("group", toGroup);
            return (new GsonBuilder().setPrettyPrinting().create().toJson(json) + "\n")
                    .getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Path manifestPath(String appId, String group) {
        Path base = appId == null ? root : root.resolve("apps").resolve(appId).resolve("g");
        Path resolved = base.resolve(group).resolve("manifest.json").normalize();
        return resolved.startsWith(root.normalize()) ? resolved : null;
    }

    private static String readBuildId(byte[] bytes) {
        try {
            JsonObject json = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            if (json.has("buildId")) {
                return json.get("buildId").getAsString();
            }
            return json.has("shellBuildId") ? json.get("shellBuildId").getAsString() : "";
        } catch (RuntimeException e) {
            return "";
        }
    }

    private void appendJournal(JournalEntry entry) throws IOException {
        JsonObject json = new JsonObject();
        json.addProperty("atMs", entry.atMs());
        json.addProperty("operator", entry.operator());
        json.addProperty("appId", entry.appId());
        json.addProperty("fromGroup", entry.fromGroup());
        json.addProperty("toGroup", entry.toGroup());
        json.addProperty("buildId", entry.buildId());
        json.addProperty("force", entry.force());
        json.addProperty("reason", entry.reason());
        Files.createDirectories(root);
        Files.writeString(root.resolve(JOURNAL), json + System.lineSeparator(), StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    }

    /** 最近的操作流水（新的在前，最多 limit 条）。 */
    public List<JournalEntry> recentJournal(int limit) throws IOException {
        Path journal = root.resolve(JOURNAL);
        if (!Files.isRegularFile(journal)) {
            return List.of();
        }
        List<String> lines = Files.readAllLines(journal, StandardCharsets.UTF_8);
        List<JournalEntry> result = new ArrayList<>();
        for (int i = lines.size() - 1; i >= 0 && result.size() < Math.max(1, limit); i--) {
            String line = lines.get(i).trim();
            if (line.isEmpty()) {
                continue;
            }
            JsonObject json = JsonParser.parseString(line).getAsJsonObject();
            result.add(new JournalEntry(json.get("atMs").getAsLong(), json.get("operator").getAsString(),
                    json.get("appId").getAsString(), json.get("fromGroup").getAsString(),
                    json.get("toGroup").getAsString(), json.get("buildId").getAsString(),
                    json.get("force").getAsBoolean(), json.get("reason").getAsString()));
        }
        return result;
    }

    /** 一个组当前指向的版本摘要。 */
    public record GroupEntry(String group, String buildId, int fileCount, long totalBytes, String updatedAt) {
    }

    /** 一次发布操作的流水。 */
    public record JournalEntry(long atMs, String operator, String appId, String fromGroup, String toGroup,
                               String buildId, boolean force, String reason) {
    }

    /** 发布结果：成功或带原因拒绝。 */
    public record ReleaseResult(boolean ok, AssetReleaseReason reason, String message, JournalEntry entry) {

        public static ReleaseResult rejected(AssetReleaseReason reason, String message) {
            return new ReleaseResult(false, reason, message, null);
        }

        public static ReleaseResult done(JournalEntry entry) {
            return new ReleaseResult(true, null, "已发布", entry);
        }
    }
}
