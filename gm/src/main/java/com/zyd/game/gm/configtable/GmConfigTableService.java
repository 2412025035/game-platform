package com.zyd.game.gm.configtable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.zyd.game.config.runtime.ConfigManifest;
import com.zyd.game.config.runtime.ConfigTableException;
import com.zyd.game.config.runtime.SnapshotZip;

/**
 * <b>接收并校验一份内容表快照</b>：上传 zip，或上传一组配置文件（必须含 {@code manifest.jsonl}）。
 *
 * <h2>它校验什么、不校验什么</h2>
 * <ul>
 *   <li><b>校验</b>：清单在、清单里每个文件都在、字节数与 sha256 都对、条目路径不越界
 *       —— 即「这份东西是不是一份完整、未被改过的快照」；</li>
 *   <li><b>不校验</b>：字段类型、跨表外键、业务规则。那些由<b>游戏服</b>在装载时做
 *       （它才有 schema 与业务上下文）。GM 只负责收件，不在管理端复制一套规则。</li>
 * </ul>
 * 复用 {@link ConfigManifest}：与游戏服用同一个实现，避免「GM 说通过、游戏服拒绝装载」。
 *
 * <h2>为什么落到 GM 自己的目录，而不是游戏服的配置目录</h2>
 * GM 与游戏服可能不在一台机器上，GM 也没有写对方文件系统的权限。
 * 所以 GM 存一份可审计的副本，并给出在目标服上执行的命令。
 *
 * <h2>为什么先写 {@code .incoming-} 再改名</h2>
 * 校验失败不能留下半个快照。同目录内改名是原子的，失败只留下一个可清理的临时目录。
 *
 * <p><b>并发</b>：无共享可变状态；并发上传靠「时间戳（毫秒）」区分目录，撞名概率可忽略，
 * 真撞上时 {@code Files.move} 会失败并回滚（不会覆盖既有快照）。
 */
@Service
@ConditionalOnProperty(name = "gm.config-tables.enabled", havingValue = "true")
public class GmConfigTableService {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private final Path dir;

    private final long maxBytes;

    /** 快照库（{@code null} = 只落本地目录，不上库）。 */
    private final com.zyd.game.misc.configsnapshot.ConfigSnapshotStore store;

    /** 上库时用的环境（{@code store != null} 时必填）。 */
    private final String env;

    /** 部署自检用：本进程是否会把快照写库。 */
    public boolean databaseEnabled() {
        return store != null;
    }

    /** 本进程使用的环境；未配置库时为 {@code null}。 */
    public String env() {
        return env;
    }

    /**
     * 生产构造：从配置装配（含可选的快照库）。
     *
     * <p>{@code gm.config-tables.jdbc.url} 留空 = 只落本地目录（旧行为）；
     * 配了 url 但没配 {@code env} 就<b>启动失败</b> —— 半可用会让人以为「上传成功了但库里没有」。
     */
    public GmConfigTableService(
            @Value("${gm.config-tables.dir:${user.dir}/gm-config-tables}") String dir,
            @Value("${gm.config-tables.max-bytes:10485760}") long maxBytes,
            @Value("${gm.config-tables.env:}") String env,
            @Value("${gm.config-tables.jdbc.url:}") String jdbcUrl,
            @Value("${gm.config-tables.jdbc.username:}") String jdbcUser,
            @Value("${gm.config-tables.jdbc.password:}") String jdbcPassword) {
        this(dir, maxBytes, buildStore(env, jdbcUrl, jdbcUser, jdbcPassword), env);
    }

    /** 用例/显式构造：不接库。 */
    GmConfigTableService(String dir, long maxBytes) {
        this(dir, maxBytes, null, null);
    }

    /** 用例/显式构造：注入存储。 */
    public GmConfigTableService(String dir, long maxBytes,
                                com.zyd.game.misc.configsnapshot.ConfigSnapshotStore store, String env) {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("gm.config-tables.max-bytes 必须为正：" + maxBytes);
        }
        this.dir = Path.of(dir).toAbsolutePath().normalize();
        this.maxBytes = maxBytes;
        this.store = store;
        this.env = env;
    }

    private static com.zyd.game.misc.configsnapshot.ConfigSnapshotStore buildStore(
            String env, String url, String user, String password) {
        if (url == null || url.isBlank()) {
            return null;
        }
        if (env == null || env.isBlank()) {
            throw new IllegalStateException("配了 gm.config-tables.jdbc.url 但没有 gm.config-tables.env："
                    + "不知道这份快照属于哪个环境，写进库会被别的环境读到");
        }
        com.zyd.game.jdbc.Jdbc jdbc = new com.zyd.game.jdbc.Jdbc(
                new com.zyd.game.jdbc.DriverManagerDataSource(url, user == null ? "" : user,
                        password == null ? "" : password));
        return new com.zyd.game.misc.configsnapshot.JdbcConfigSnapshotStore(jdbc);
    }

    /** 上传的一个文件（与 Spring 的 MultipartFile 解耦，便于用例直接构造）。 */
    public record UploadedFile(String fileName, byte[] content) {
    }

    /**
     * 收下一份快照。
     *
     * @param label 用户给的名字（进目录名，只保留安全字符）；可为空
     * @param files 一个 zip，或一组配置文件（必须含 {@code manifest.jsonl}）
     * @return 入库结果与执行命令
     * @throws IllegalArgumentException 参数问题（没文件、太大、文件名越界）
     * @throws ConfigTableException     不是一份完整快照（清单缺失 / 哈希不符 / 越界路径）
     */
    public GmConfigTableView store(String label, List<UploadedFile> files) throws IOException {
        return store(label, "unknown", files);
    }

    /**
     * 收下一份快照（带上传者）。
     *
     * @param label    用户给的名字（进目录名，只保留安全字符）；可为空
     * @param operator 上传者（GM 账号；写库审计用）
     * @param files    一个 zip，或一组配置文件（必须含 {@code manifest.jsonl}）
     * @return 入库结果与执行命令
     * @throws IllegalArgumentException 参数问题（没文件、太大、文件名越界）
     * @throws ConfigTableException     不是一份完整快照（清单缺失 / 哈希不符 / 越界路径）
     */
    public GmConfigTableView store(String label, String operator, List<UploadedFile> files)
            throws IOException {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("没有上传任何文件");
        }
        long total = 0;
        for (UploadedFile file : files) {
            total += file.content() == null ? 0 : file.content().length;
        }
        if (total > maxBytes) {
            throw new IllegalArgumentException("上传内容过大：" + total + " 字节，上限 " + maxBytes);
        }

        Files.createDirectories(dir);
        String stamp = STAMP.format(LocalDateTime.now());
        Path incoming = dir.resolve(".incoming-" + stamp);
        deleteRecursively(incoming);
        Files.createDirectories(incoming);
        try {
            if (files.size() == 1 && isZip(files.get(0).fileName())) {
                unzip(files.get(0).content(), incoming);
            } else {
                writeFiles(files, incoming);
            }
            List<ConfigManifest.Entry> entries = ConfigManifest.verify(incoming, List.of());
            String snapshotId = ConfigManifest.snapshotId(incoming);

            Path target = dir.resolve(stamp + (label == null || label.isBlank()
                    ? "" : "-" + sanitize(label)));
            Files.move(incoming, target);
            if (store != null) {
                // 落库：内容 = 与磁盘目录一致的确定性 zip（同一目录两次打包字节相同）。
                store.save(env, snapshotId, SnapshotZip.pack(target), operator,
                        label == null ? "" : label, System.currentTimeMillis());
            }
            return view(target, snapshotId, entries);
        } catch (RuntimeException | IOException e) {
            deleteRecursively(incoming);
            throw e;
        }
    }

    /**
     * 把生效指针切到指定快照（库模式）。
     *
     * <p>只改库，不通知游戏服 —— 通知由 {@code apply} 负责，两步分开是为了让操作员
     * 能「先切好、看清楚了再通知」。
     *
     * @param snapshotId 清单哈希
     * @return {@code true} = 切换完成
     * @throws IllegalStateException 本进程没配快照库
     */
    public boolean activate(String snapshotId) {
        if (store == null) {
            throw new IllegalStateException("本进程没有配 gm.config-tables.jdbc.url，"
                    + "快照只落本地目录、不能切换生效（请改用 reload_tables 命令）");
        }
        return store.activate(env, snapshotId);
    }

    /**
     * 列出已入库的快照（新的在前）。
     *
     * <p>读不出清单的目录直接跳过：它可能是一次失败的残留，列出来只会误导操作员。
     */
    public List<GmConfigTableView> list() throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<GmConfigTableView> views = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            List<Path> children = stream
                    .filter(Files::isDirectory)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .toList();
            for (Path child : children) {
                try {
                    List<ConfigManifest.Entry> entries = ConfigManifest.read(child);
                    views.add(view(child, ConfigManifest.snapshotId(child), entries));
                } catch (ConfigTableException ignored) {
                    // 不是一份有效快照（残留目录）：不列。
                }
            }
        }
        return views;
    }

    private GmConfigTableView view(Path target, String snapshotId, List<ConfigManifest.Entry> entries) {
        long total = entries.stream().mapToLong(ConfigManifest.Entry::bytes).sum();
        List<GmConfigTableView.TableEntry> tables = entries.stream()
                .map(e -> new GmConfigTableView.TableEntry(e.table(), e.file(), e.bytes()))
                .toList();
        String apply = store == null
                ? "reload_tables " + target + " persist"
                : "在 GM 页面点「切换生效并通知」（按 snapshotId 通知游戏服从库取）";
        return new GmConfigTableView(target.toString(), snapshotId.substring(0, 12), snapshotId, total,
                tables, apply, scopeNote(tables));
    }

    /**
     * <b>热更边界的人读提示</b>：哪些表会被替换、哪些进程收不到。
     *
     * <p>写在这里而不是散在页面上，是因为这三条边界是<b>同一件事</b>：
     * 「这份快照只替换清单里的表」+「只有按库加载的进程能换」+「其余策划表还没纳入产物」。
     * 分开写必然漂移，而漂移的表现是操作员以为「所有策划配置都热更了」。
     *
     * @param tables 这份快照里的表
     * @return 一段人读文本（中文；页面直接显示）
     */
    static String scopeNote(List<GmConfigTableView.TableEntry> tables) {
        StringBuilder names = new StringBuilder();
        for (GmConfigTableView.TableEntry entry : tables) {
            names.append(names.length() == 0 ? "" : "、").append(entry.table());
        }
        return "只替换这份快照里的表（" + (names.length() == 0 ? "清单为空" : names) + "），"
                + "其余策划配置还没纳入内容表产物，改它们要发版；"
                + "且只对按库加载内容表的进程生效（configSource=db，默认）——"
                + "按文件加载的进程会回 UNSUPPORTED_TABLES，需在目标服执行 reload_tables <目录>。";
    }

    private static boolean isZip(String fileName) {
        return fileName != null && fileName.toLowerCase().endsWith(".zip");
    }

    private static String sanitize(String label) {
        String safe = label.replaceAll("[^A-Za-z0-9._-]", "_");
        return safe.length() <= 40 ? safe : safe.substring(0, 40);
    }

    /** 写入一组配置文件；文件名必须是相对路径且不越界。 */
    private static void writeFiles(List<UploadedFile> files, Path target) throws IOException {
        for (UploadedFile file : files) {
            String name = file.fileName() == null ? "" : file.fileName().replace('\\', '/');
            if (name.isBlank() || name.startsWith("/") || name.contains("../")) {
                throw new IllegalArgumentException("文件名不合法（不接受绝对路径与 ..）：" + file.fileName());
            }
            Path resolved = target.resolve(name).normalize();
            if (!resolved.startsWith(target)) {
                throw new IllegalArgumentException("文件名越界：" + file.fileName());
            }
            Path parent = resolved.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(resolved, file.content() == null ? new byte[0] : file.content());
        }
    }

    /**
     * 解压 zip，拒绝越界条目。
     *
     * <p>没有这条检查时，一个 {@code ../../x} 条目会把文件写到上传目录之外。
     */
    static void unzip(byte[] content, Path target) throws IOException {
        try (InputStream bytes = new java.io.ByteArrayInputStream(content);
             ZipInputStream in = new ZipInputStream(bytes)) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                Path resolved = target.resolve(entry.getName()).normalize();
                if (!resolved.startsWith(target)) {
                    throw new ConfigTableException("zip 里有越界路径（不允许写到目标目录之外）："
                            + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                } else {
                    Path parent = resolved.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    try (OutputStream out = Files.newOutputStream(resolved)) {
                        in.transferTo(out);
                    }
                }
            }
        }
    }

    private static void deleteRecursively(Path path) {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (var stream = Files.walk(path)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        } catch (IOException ignored) {
            // 清理失败只留下临时目录，不影响本次结论。
        }
    }

    /** 实际使用的目录（部署自检与用例用）。 */
    public Path dir() {
        return dir;
    }
}
