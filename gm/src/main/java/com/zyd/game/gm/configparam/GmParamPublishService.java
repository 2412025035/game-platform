package com.zyd.game.gm.configparam;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

import com.zyd.game.config.params.ParamEntry;
import com.zyd.game.config.params.ParamsSnapshot;
import com.zyd.game.gm.peer.GmPeerCalls;
import com.zyd.game.misc.configparam.ConfigParamStore;
import com.zyd.game.misc.configparam.ConfigParamValue;
import com.zyd.game.misc.configparam.publish.ConfigParamBaseWriter;

/**
 * <b>「读一份运营参数快照，热更到服务器」</b>：GM 侧的一键发布。
 *
 * <h2>它把哪四步压成了一步</h2>
 * 原来的路径是「Excel 导出 {@code params.jsonl} → ParamPublishMain 生成增量 SQL →
 * 人工 review 后执行 → 通知游戏服刷新」。本类保留前两步产出的<b>文件</b>作为输入，
 * 把后两步合起来：写 {@code config_param}（同一事务里写 {@code config_param_publish} 记录）
 * 然后逐台调对端的 {@code reload.config}（上下文 {@code params=true}）。
 *
 * <h2>四条硬规则</h2>
 * <ul>
 * <li><b>只写变化行</b>：值没变的行不碰 {@code UpdatedAtMs}。整批重写会让「这批到底改了什么」
 * 从表里看不出来，也会把 {@code Version} 覆盖成同一批而丢掉「上次是哪批写的」。</li>
 * <li><b>遮蔽必须报告</b>：某个键当前有生效的 GM 覆盖时，写入的新 base <b>不会立刻生效</b>
 * （读取侧仍取覆盖值）。报告里不写这一条，「推了没生效」必然发生一次。</li>
 * <li><b>默认 dry-run</b>：{@code dryRun=true} 只算不动。写 base 是永久改动，
 * 与内容表上传（写的是不可变快照、可回滚）不同 —— 这里没有「换回上一份」的按钮。</li>
 * <li><b>通知失败不回滚</b>：base 已经在库里换了。要补救就重发同一份文件
 * （幂等：没有变化时不会重复写），或在目标服手工执行一次刷新。</li>
 * </ul>
 *
 * <h2>失败语义</h2>
 * 参数非法（文件格式、行数矛盾、路径不在白名单）→ {@link IllegalArgumentException} /
 * {@link IOException}，<b>一个字节都没写</b>；写库失败 → 抛出（事务回滚，base 与记录都回到原样）；
 * 通知失败 → <b>不算失败</b>，逐台结论放进应答，由操作员决定是否重试。
 *
 * <h2>为什么路径模式要白名单</h2>
 * 「读线上环境里已经放好的文件」是运维最常用的形态（不必从本机再传一遍），
 * 但「任意路径可读」等于把管理端变成一个文件读取器。所以只允许配置里列出的根目录，
 * 并且按 {@code toRealPath()} 判（符号链接指到白名单外也会被拒）。
 *
 * <p><b>并发</b>：无共享可变状态；{@code writer} / {@code store} 自身线程安全。
 * 两个并发发布会各自在事务里拿到不同批次号（见 {@code JdbcConfigParamBaseWriter}）。
 */
public final class GmParamPublishService {

    private final GmConfigParamProperties params;

    private final GmParamPublishProperties publish;

    private final ConfigParamBaseWriter writer;

    private final ConfigParamStore store;

    private final GmPeerCalls.Caller caller;

    private final LongSupplier clock;

    /**
     * 生产用构造：系统时钟。
     *
     * @param params  参数管理配置（取环境名）
     * @param publish 发布配置（白名单、上限、对端、口令、超时）
     * @param writer  写入侧（写 {@code config_param} 与发布记录）
     * @param store   读取侧（只用来判断「哪些键被覆盖遮蔽」）
     * @param caller  调对端的调用器
     */
    public GmParamPublishService(
            GmConfigParamProperties params, GmParamPublishProperties publish,
            ConfigParamBaseWriter writer, ConfigParamStore store, GmPeerCalls.Caller caller) {
        this(params, publish, writer, store, caller, System::currentTimeMillis);
    }

    /**
     * 指定时钟（用例要固定时间）。
     *
     * @param params  参数管理配置
     * @param publish 发布配置
     * @param writer  写入侧
     * @param store   读取侧
     * @param caller  调对端的调用器
     * @param clock   时钟（epoch 毫秒）
     */
    public GmParamPublishService(
            GmConfigParamProperties params, GmParamPublishProperties publish,
            ConfigParamBaseWriter writer, ConfigParamStore store, GmPeerCalls.Caller caller,
            LongSupplier clock) {
        if (params == null || publish == null || writer == null || store == null || caller == null) {
            throw new IllegalArgumentException("params / publish / writer / store / caller 都不能是 null");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock 不能是 null");
        }
        this.params = params;
        this.publish = publish;
        this.writer = writer;
        this.store = store;
        this.caller = caller;
        this.clock = clock;
    }

    /**
     * 发布一份<b>已经读进内存</b>的快照（上传模式）。
     *
     * @param operator   操作员（来自认证会话，不由请求体给）
     * @param sourceName 来源名（上传的文件名），进发布记录与应答
     * @param content    文件内容（UTF-8 的 {@code params.jsonl}）
     * @param reason     为什么发布（可空）
     * @param dryRun     {@code true} 只算不写
     * @param notify     {@code true} 且写库成功时逐台通知
     * @return 发布结果
     * @throws IOException              内容不是合法的快照（消息带行号）
     * @throws IllegalArgumentException 参数非法、或内容超过上限
     */
    public GmParamPublishView publish(String operator, String sourceName, byte[] content,
                                      String reason, boolean dryRun, boolean notify)
            throws IOException {
        return publish(operator, sourceName, content, reason, dryRun, notify, false);
    }

    /**
     * 发布一份快照，并可选「只补通知」。
     *
     * @param operator   操作员
     * @param sourceName 来源名
     * @param content    文件内容
     * @param reason     为什么发布（可空）
     * @param dryRun     {@code true} 只算不写
     * @param notify     {@code true} 时通知对端
     * @param force      {@code true} 时<b>即使没有变化也通知</b>（用于「参数已经是最新的，
     *                   但有台服没收到上一次通知」这种补通知；requestId 会换一个，
     *                   对端据此重新读一次参数，代价只是多一次 {@code SELECT}）
     * @return 发布结果
     * @throws IOException              内容不是合法的快照（消息带行号）
     * @throws IllegalArgumentException 参数非法、或内容超过上限
     */
    public GmParamPublishView publish(String operator, String sourceName, byte[] content,
                                      String reason, boolean dryRun, boolean notify, boolean force)
            throws IOException {
        return publish(operator, sourceName, content, reason, dryRun, notify, force, true);
    }

    /**
     * 发布一份快照（显式指定是否整表替换）。
     *
     * @param operator   操作员
     * @param sourceName 来源名
     * @param content    文件内容
     * @param reason     为什么发布（可空）
     * @param dryRun     {@code true} 只算不写
     * @param notify     {@code true} 时通知对端
     * @param force      {@code true} 时即使没有变化也通知（补通知）
     * @param prune      {@code true} = 整表替换（文件里没有的键删掉）；{@code false} = 只 upsert
     * @return 发布结果
     * @throws IOException              内容不是合法的快照（消息带行号）
     * @throws IllegalArgumentException 参数非法、或内容超过上限
     */
    public GmParamPublishView publish(String operator, String sourceName, byte[] content,
                                      String reason, boolean dryRun, boolean notify, boolean force,
                                      boolean prune) throws IOException {
        requireText(operator, "操作员");
        if (content == null) {
            throw new IllegalArgumentException("上传内容为空（要传 params.jsonl）");
        }
        if (content.length > publish.maxBytes()) {
            throw new IllegalArgumentException("内容过大：" + content.length + " 字节，上限 "
                    + publish.maxBytes() + "（运营参数是几十到几百行，超过这个量的东西不是参数文件）");
        }
        String source = sourceName == null || sourceName.isBlank() ? "上传的 file 字段" : sourceName;
        return apply(operator, source, content, reason, dryRun, notify, force, prune);
    }

    /**
     * 发布 GM 主机上<b>已经存在</b>的一份快照（路径模式：读线上环境里的文件）。
     *
     * @param operator 操作员
     * @param file     文件路径（必须落在 {@code gm.params.publish.allowed-roots} 之内）
     * @param reason   为什么发布（可空）
     * @param dryRun   {@code true} 只算不写
     * @param notify   {@code true} 且写库成功时逐台通知
     * @return 发布结果
     * @throws IOException              读不了、不是普通文件、超过上限、或路径不在白名单
     * @throws IllegalArgumentException 参数非法
     */
    public GmParamPublishView publishFile(String operator, Path file, String reason,
                                          boolean dryRun, boolean notify) throws IOException {
        return publishFile(operator, file, reason, dryRun, notify, false, true);
    }

    /**
     * 路径模式发布，并可选「只补通知」。
     *
     * @param operator 操作员
     * @param file     文件路径
     * @param reason   为什么发布（可空）
     * @param dryRun   {@code true} 只算不写
     * @param notify   {@code true} 时通知对端
     * @param force    {@code true} 时即使没有变化也通知（补通知用）
     * @return 发布结果
     * @throws IOException 读不了、不是普通文件、超过上限、或路径不在白名单
     */
    public GmParamPublishView publishFile(String operator, Path file, String reason,
                                          boolean dryRun, boolean notify, boolean force)
            throws IOException {
        return publishFile(operator, file, reason, dryRun, notify, force, true);
    }

    /**
     * 路径模式发布，显式指定是否整表替换。
     *
     * @param operator 操作员
     * @param file     文件路径
     * @param reason   为什么发布（可空）
     * @param dryRun   {@code true} 只算不写
     * @param notify   {@code true} 时通知对端
     * @param force    {@code true} 时即使没有变化也通知（补通知用）
     * @param prune    {@code true} = 整表替换
     * @return 发布结果
     * @throws IOException 读不了、不是普通文件、超过上限、或路径不在白名单
     */
    public GmParamPublishView publishFile(String operator, Path file, String reason,
                                          boolean dryRun, boolean notify, boolean force,
                                          boolean prune) throws IOException {
        requireText(operator, "操作员");
        if (file == null) {
            throw new IllegalArgumentException("路径不能为空");
        }
        Path real = requireAllowed(file);
        if (!Files.isRegularFile(real)) {
            throw new IOException("不是普通文件：" + real);
        }
        long size = Files.size(real);
        if (size > publish.maxBytes()) {
            throw new IOException("文件过大：" + size + " 字节，上限 " + publish.maxBytes() + "：" + real);
        }
        return apply(operator, real.toString(), Files.readAllBytes(real), reason, dryRun, notify,
                force, prune);
    }

    private GmParamPublishView apply(String operator, String source, byte[] content,
                                     String reason, boolean dryRun, boolean notify, boolean force)
            throws IOException {
        return apply(operator, source, content, reason, dryRun, notify, force, true);
    }

    /**
     * 真正干活的那一段。
     *
     * @param prune {@code true} = 整表替换：库里本环境有、文件里没有的键要删掉
     */
    private GmParamPublishView apply(String operator, String source, byte[] content,
                                     String reason, boolean dryRun, boolean notify, boolean force,
                                     boolean prune) throws IOException {
        String env = params.env();
        String digest = sha256(content);
        List<ParamEntry> parsed = ParamsSnapshot.uniqueSorted(
                ParamsSnapshot.parse(source, new String(content, StandardCharsets.UTF_8)));

        Map<String, String> base = writer.currentBase(env);
        List<ParamEntry> changed = new ArrayList<ParamEntry>();
        Set<String> keep = new LinkedHashSet<String>();
        int inserted = 0;
        int updated = 0;
        int unchanged = 0;
        for (ParamEntry row : parsed) {
            String id = ConfigParamBaseWriter.baseKey(row.table(), row.key());
            keep.add(id);
            String old = base.get(id);
            if (old != null && old.equals(row.value())) {
                unchanged++;
                continue;
            }
            changed.add(row);
            if (old == null) {
                inserted++;
            } else {
                updated++;
            }
        }

        // 整表替换的另一半：文件里没有的旧键。只取本环境的（base 本身就是按环境查的）。
        List<ConfigParamBaseWriter.Ref> deletions = new ArrayList<ConfigParamBaseWriter.Ref>();
        if (prune) {
            for (Map.Entry<String, String> entry : base.entrySet()) {
                if (keep.contains(entry.getKey())) {
                    continue;
                }
                int sep = entry.getKey().indexOf('\u0000');
                deletions.add(new ConfigParamBaseWriter.Ref(
                        entry.getKey().substring(0, sep), entry.getKey().substring(sep + 1)));
            }
            deletions.sort(Comparator.comparing(ConfigParamBaseWriter.Ref::table)
                    .thenComparing(ConfigParamBaseWriter.Ref::key));
        }

        List<String> masked = masked(changed);
        List<String> deletedIds = new ArrayList<String>(deletions.size());
        for (ConfigParamBaseWriter.Ref ref : deletions) {
            deletedIds.add(ref.table() + "." + ref.key());
        }
        long nowMs = clock.getAsLong();
        if (dryRun) {
            return new GmParamPublishView(false, env, source, digest, parsed.size(),
                    inserted, updated, unchanged, deletions.size(), null, masked,
                    List.of(), deletedIds, prune);
        }
        if (changed.isEmpty() && deletions.isEmpty()) {
            // 没有变化就不写库。通知默认也跳过：否则每台会白刷一遍参数，
            // 日志里看起来像一次真实发布。force=true 是给「参数已经是最新的，
            // 但有台服没收到上一次通知」这种补通知用的，requestId 换一个即可。
            List<GmPeerCalls.PeerOutcome> peers = (notify && force)
                    ? notifyPeers("params:force:" + nowMs, publish.peers())
                    : List.of();
            return new GmParamPublishView(true, env, source, digest, parsed.size(),
                    0, 0, unchanged, 0, null, masked, peers, List.of(), prune);
        }

        long batch = writer.publish(env, changed, deletions, source, digest, parsed.size(),
                operator, reason == null ? "" : reason, nowMs);
        return new GmParamPublishView(true, env, source, digest, parsed.size(),
                inserted, updated, unchanged, deletions.size(), batch, masked,
                notify ? notifyPeers("params:" + batch, publish.peers()) : List.of(),
                deletedIds, prune);
    }

    /** 本次要写的键里，哪些正被生效覆盖遮蔽（写了也不会立刻生效）。 */
    private List<String> masked(List<ParamEntry> changed) {
        if (changed.isEmpty()) {
            return List.of();
        }
        Set<String> targets = new LinkedHashSet<String>();
        for (ParamEntry row : changed) {
            targets.add(ConfigParamBaseWriter.baseKey(row.table(), row.key()));
        }
        List<String> masked = new ArrayList<String>();
        for (ConfigParamValue value : store.all()) {
            if (!value.isOverridden()) {
                continue;
            }
            if (!targets.contains(ConfigParamBaseWriter.baseKey(value.table(), value.key()))) {
                continue;
            }
            masked.add(value.id() + "  被 override 遮蔽（" + value.override().operator()
                    + "，override=" + value.override().value()
                    + "，原因是 " + (value.override().reason().isEmpty()
                            ? "(未写)" : value.override().reason())
                    + "；覆盖长期生效，要让它失效须显式撤销）");
        }
        return masked;
    }

    /**
     * 逐台通知。
     *
     * <p>上下文带 {@code requestId}（去重）、{@code params=true}（只刷参数）与可选口令；
     * <b>不带 {@code kick}</b>：参数改了通常不需要玩家重连。
     *
     * @param requestId 去重 id；同一次发布重试要带同一个（对端据此跳过已处理过的）
     * @param peers     对端列表
     * @return 逐台结论（顺序与配置一致）
     */
    private List<GmPeerCalls.PeerOutcome> notifyPeers(String requestId, List<String> peers) {
        List<GmPeerCalls.PeerOutcome> outcomes = new ArrayList<GmPeerCalls.PeerOutcome>();
        if (peers.isEmpty()) {
            return outcomes;
        }
        for (String peer : peers) {
            Map<String, String> context = new LinkedHashMap<String, String>();
            context.put("requestId", requestId);
            context.put("params", "true");
            if (!publish.token().isEmpty()) {
                context.put("token", publish.token());
            }
            try {
                outcomes.add(new GmPeerCalls.PeerOutcome(peer, true, caller.call(peer, context)));
            } catch (Exception e) {
                outcomes.add(new GmPeerCalls.PeerOutcome(peer, false, describe(e)));
            }
        }
        return outcomes;
    }

    /**
     * 路径白名单判定。
     *
     * <p>用 {@code toRealPath()} 而不是 {@code normalize()}：白名单里写的是目录，
     * 但请求可以给「目录/../别处」或符号链接；只有解析出真实路径才能判断它到底落在哪。
     */
    private Path requireAllowed(Path file) throws IOException {
        if (publish.allowedRoots().isEmpty()) {
            throw new IllegalArgumentException(
                    "本进程没有配置 gm.params.publish.allowed-roots，不能按路径读文件（改用上传）");
        }
        Path real = file.toRealPath();
        for (String root : publish.allowedRoots()) {
            Path rootPath = Path.of(root).toRealPath();
            if (real.startsWith(rootPath)) {
                return real;
            }
        }
        throw new IllegalArgumentException("路径不在允许的根目录里：" + real
                + "（允许的根：" + String.join("，", publish.allowedRoots()) + "）");
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + "不能为空");
        }
    }

    /** 内容摘要：同一份文件重复发布会得到同一个值，便于「这份是不是发过」的核对。 */
    static String sha256(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(content);
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // JDK 必须提供 SHA-256（规范要求）；走到这里说明 JDK 被裁剪过，不能静默降级。
            throw new IllegalStateException("JVM 不提供 SHA-256", e);
        }
    }
}
