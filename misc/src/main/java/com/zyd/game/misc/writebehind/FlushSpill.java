package com.zyd.game.misc.writebehind;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;

/**
 * <b>关服兜底：把「没刷进库的内容」写到本地文件，下次启动补写</b>。
 *
 * <h2>为什么需要它</h2>
 * 「关服时必须刷进库」在数据库不可用时靠重试做不到 —— 重试只是在赌库会在几百毫秒内回来。
 * 写缓存的条目是玩家资产，丢掉之后没有任何地方能重建（流水也没落库）。
 * 所以最后一道保险是把待落库内容<b>落盘</b>：它不要求库可用，只要求磁盘可写。
 *
 * <h2>文件格式（JSONL，一行一条）</h2>
 * <pre>
 * {"t":"#meta","at":1764400000000,"modules":["item"]}
 * {"t":"item","p":{"kind":"balance","userId":7,"type":"CURRENCY","defineId":1101001,"delta":20}}
 * </pre>
 * 第一行是元信息（时间 + 有哪些模块），之后每条都带模块名 —— 补写时按名字找目标，
 * <b>找不到就整份文件都不删</b>（模块被下线了，人得决定怎么处理，而不是让程序替他丢掉）。
 *
 * <h2>为什么是「快照 → 放回 → 再刷」而不是「重放写操作」</h2>
 * 放回走的是目标自己的 {@link FlushTarget#restorePending}，所以补写与正常刷库是同一条路径 ——
 * 不需要第二套写入逻辑，也不会因为「重放时业务规则变了」而写出与当时不同的结果。
 *
 * <p><b>并发</b>：写只在关服线程；读只在启动线程（此时还没有别的写者）。
 */
public final class FlushSpill {

    /** 元信息行的 {@code t} 值（模块名不允许以 {@code #} 开头，不会撞）。 */
    private static final String META = "#meta";

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private static final TypeToken<Map<String, Object>> MAP_TYPE = new TypeToken<Map<String, Object>>() {
    };

    private FlushSpill() {
    }

    /**
     * 把注册表里所有待落库内容写成一个文件（先写临时文件再原子改名）。
     *
     * <p><b>为什么用临时文件 + 改名</b>：关服时被强杀会让写了一半的文件留下，
     * 而半份 JSONL 看起来像「合法的少量数据」—— 补写时不会报错，只会少写几条。
     * 原子改名保证「文件存在 = 内容完整」。
     *
     * @param file     目标文件
     * @param registry 注册表
     * @return 写入的条目数（0 = 没有待落库内容，不会创建文件）
     * @throws IOException 写失败
     */
    public static int write(Path file, FlushRegistry registry) throws IOException {
        List<String> lines = new ArrayList<>();
        for (String name : registry.names()) {
            Optional<FlushTarget> target = registry.target(name);
            if (target.isEmpty()) {
                continue;
            }
            for (Map<String, Object> entry : target.get().snapshotPending()) {
                Map<String, Object> wrapper = new LinkedHashMap<>();
                wrapper.put("t", name);
                wrapper.put("p", entry);
                lines.add(GSON.toJson(wrapper));
            }
        }
        if (lines.isEmpty()) {
            return 0;
        }
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("t", META);
        meta.put("at", System.currentTimeMillis());
        meta.put("modules", registry.names());

        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        List<String> all = new ArrayList<>(lines.size() + 1);
        all.add(GSON.toJson(meta));
        all.addAll(lines);
        Files.write(temp, all, StandardCharsets.UTF_8);
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return lines.size();
    }

    /**
     * 把文件内容放回各模块并立刻刷一次，成功后删除文件。
     *
     * @param file     文件
     * @param registry 注册表
     * @return 结果；{@code deleted=false} 时文件仍在（调用方要打日志告诉运维）
     * @throws IOException 读失败（文件存在但读不了，属于要人处理的情况）
     */
    public static ReplayResult replay(Path file, FlushRegistry registry) throws IOException {
        if (!Files.isRegularFile(file)) {
            return new ReplayResult(0, List.of(), List.of(), false, "没有兜底文件");
        }
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        Map<String, List<Map<String, Object>>> byModule = new LinkedHashMap<>();
        int lineNo = 0;
        for (String line : lines) {
            lineNo++;
            if (line.isBlank()) {
                continue;
            }
            JsonObject object;
            try {
                object = JsonParser.parseString(line).getAsJsonObject();
            } catch (RuntimeException e) {
                throw new IOException(file + " 第 " + lineNo + " 行不是合法 JSON：" + line, e);
            }
            String module = object.has("t") ? object.get("t").getAsString() : "";
            if (module.isEmpty() || META.equals(module)) {
                continue;
            }
            if (!object.has("p")) {
                throw new IOException(file + " 第 " + lineNo + " 行缺 p（内容）：" + line);
            }
            Map<String, Object> payload = GSON.fromJson(object.get("p"), MAP_TYPE.getType());
            byModule.computeIfAbsent(module, ignored -> new ArrayList<>()).add(payload);
        }

        int restored = 0;
        List<String> unknown = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : byModule.entrySet()) {
            String module = entry.getKey();
            Optional<FlushTarget> target = registry.target(module);
            if (target.isEmpty()) {
                unknown.add(module);
                continue;
            }
            try {
                restored += target.get().restorePending(entry.getValue());
                registry.flushNow(module);
                if (target.get().pendingCount() > 0) {
                    failed.add(module + "（还剩 " + target.get().pendingCount() + " 条没落库）");
                }
            } catch (RuntimeException e) {
                failed.add(module + "（" + e.getMessage() + "）");
            }
        }
        boolean deleted = unknown.isEmpty() && failed.isEmpty();
        if (deleted) {
            Files.deleteIfExists(file);
        }
        return new ReplayResult(restored, unknown, failed, deleted,
                deleted ? "补写完成，文件已删除" : "补写未完成，文件保留：" + file);
    }

    /**
     * 补写结果。
     *
     * @param restored 放回的条目数
     * @param unknown  文件里有、但当前进程没有注册的模块（<b>文件不会删</b>）
     * @param failed   放回或刷库失败的模块（<b>文件不会删</b>）
     * @param deleted  文件是否已删除
     * @param detail   给人看的一句话
     */
    public record ReplayResult(int restored, List<String> unknown, List<String> failed,
                               boolean deleted, String detail) {

        public ReplayResult {
            unknown = List.copyOf(unknown);
            failed = List.copyOf(failed);
        }
    }

    /** 便于调用方把 {@link IOException} 当运行期异常处理（启动链上是这样用的）。 */
    public static UncheckedIOException unchecked(IOException e) {
        return new UncheckedIOException(e);
    }
}
