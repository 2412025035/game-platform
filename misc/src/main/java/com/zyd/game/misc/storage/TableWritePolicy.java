package com.zyd.game.misc.storage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>表级写模式登记表</b>：哪张表走立即写、哪张走快照、哪张只追加，以及为什么。
 *
 * <h2>为什么要有一张全局登记表</h2>
 * 「这张表可以延迟刷」是设计时的一次判断，而代码里能体现它的只有「它被接进了哪个实现」。
 * 没有登记表时，下一个人把一张「返回前必须落库」的表接进快照缓存，编译能过、用例也可能过，
 * 只有线上出现「GM 改了玩家看不到」时才会被发现。登记表把这条判断变成可检查的声明。
 *
 * <h2>为什么是进程级静态表</h2>
 * 组合根在启动期登记一次，之后仓储实现（{@link WriteModeGuard}）与守卫用例都按表名查它。
 * 做成实例会让每个仓储都多一个构造参数，而它的值在进程内是唯一的。
 * 代价是静态可变状态：用例之间必须调用 {@link #resetForTests()}，生产代码不得调用。
 *
 * <h2>登记内容</h2>
 * <ul>
 *   <li>{@code table} —— 表名（不带库名、不带点）；</li>
 *   <li>{@code mode} —— {@link WriteMode}；</li>
 *   <li>{@code semantics} —— {@link WriteSemantics}；模式决定它（见下）；</li>
 *   <li>{@code maxStalenessMs} —— 读者最多可能落后多久；立即写必须是 0；</li>
 *   <li>{@code reason} —— 为什么选这个模式。没有理由的登记等于没登记。</li>
 * </ul>
 *
 * <p><b>模式与语义的绑定</b>：快照只能写绝对值（否则缓存里的旧值会覆盖库里的新值），
 * 只追加只能写追加（否则唯一键失去意义）。立即写两种都可以（条件更新也是「写到一个确定状态」）。
 *
 * <p><b>并发</b>：登记只在启动期单线程进行；读取可来自任意线程（{@link ConcurrentHashMap}）。
 */
public record TableWritePolicy(String table, WriteMode mode, WriteSemantics semantics,
                               long maxStalenessMs, String reason) {

    private static final Map<String, TableWritePolicy> REGISTRY = new ConcurrentHashMap<>();

    public TableWritePolicy {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("表名不能为空");
        }
        if (table.contains(".") || table.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("表名不能带点或空白（它是不带库名的表名）：「" + table + "」");
        }
        if (mode == null || semantics == null) {
            throw new IllegalArgumentException("表 " + table + " 的模式与语义不能为 null");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("表 " + table + " 必须写明选这个模式的理由");
        }
        if (maxStalenessMs < 0) {
            throw new IllegalArgumentException("表 " + table + " 的 maxStalenessMs 不能为负：" + maxStalenessMs);
        }
        if (mode == WriteMode.IMMEDIATE && maxStalenessMs != 0) {
            throw new IllegalArgumentException("表 " + table + " 是立即写，maxStalenessMs 必须为 0："
                    + "「立即」的定义就是返回前已落库");
        }
        if (mode == WriteMode.SNAPSHOT && semantics != WriteSemantics.ABSOLUTE) {
            throw new IllegalArgumentException("表 " + table + " 是快照模式，语义必须是 ABSOLUTE："
                    + "缓存权威 + 增量语义会让旧值覆盖新值");
        }
        if (mode == WriteMode.APPEND_ONLY && semantics != WriteSemantics.APPEND) {
            throw new IllegalArgumentException("表 " + table + " 是只追加模式，语义必须是 APPEND");
        }
    }

    /**
     * 登记一张表（启动期单线程调用）。
     *
     * @return 登记后的策略
     * @throws IllegalStateException 同一张表登记过（重复登记会让「哪份声明生效」取决于顺序）
     */
    public static TableWritePolicy register(String table, WriteMode mode, WriteSemantics semantics,
                                            long maxStalenessMs, String reason) {
        TableWritePolicy policy = new TableWritePolicy(table, mode, semantics, maxStalenessMs, reason);
        TableWritePolicy existing = REGISTRY.putIfAbsent(table, policy);
        if (existing != null) {
            throw new IllegalStateException("表 " + table + " 已经登记过写模式（"
                    + existing.mode() + "），不能重复登记：两张声明同时存在时，"
                    + "「哪份生效」取决于登记顺序");
        }
        return policy;
    }

    /** 查一张表；没登记时为空。 */
    public static Optional<TableWritePolicy> find(String table) {
        return Optional.ofNullable(REGISTRY.get(table));
    }

    /**
     * 登记一张表；已经登记且声明完全相同时直接复用，声明不同则抛。
     *
     * <p>用于「平台级声明表」（{@link PlatformWriteModes}）：每个进程的启动链都可能调它，
     * 重复调用必须安全；但同一个进程里同一张表出现两份<b>不同</b>的声明时，
     * 「哪份生效」取决于调用顺序 —— 那是必须当场报错的配置错误。
     *
     * @return 生效的策略（新登记或已存在的同一声明）
     * @throws IllegalStateException 同一张表已有不同声明
     */
    public static TableWritePolicy registerIfAbsent(String table, WriteMode mode,
                                                    WriteSemantics semantics, long maxStalenessMs,
                                                    String reason) {
        TableWritePolicy policy = new TableWritePolicy(table, mode, semantics, maxStalenessMs, reason);
        TableWritePolicy existing = REGISTRY.putIfAbsent(table, policy);
        if (existing != null && !existing.equals(policy)) {
            throw new IllegalStateException("表 " + table + " 已登记为 " + existing.mode() + "/"
                    + existing.semantics() + "（" + existing.reason() + "），与本次声明 " + mode + "/"
                    + semantics + "（" + reason + "）不同：同一张表的写模式在进程内必须唯一");
        }
        return existing == null ? policy : existing;
    }

    /**
     * 查一张表；没登记时抛。
     *
     * @throws IllegalStateException 没有登记（组合根漏了，或表名写错）
     */
    public static TableWritePolicy of(String table) {
        TableWritePolicy policy = REGISTRY.get(table);
        if (policy == null) {
            throw new IllegalStateException("表「" + table + "」没有登记写模式："
                    + "在组合根调用 TableWritePolicy.register(...)，否则没人能判断它能不能延迟刷");
        }
        return policy;
    }

    /** 已登记的全部策略（按表名排序，便于日志与守卫断言）。 */
    public static List<TableWritePolicy> all() {
        List<TableWritePolicy> all = new ArrayList<>(REGISTRY.values());
        all.sort(Comparator.comparing(TableWritePolicy::table));
        return all;
    }

    /**
     * 清空登记表。
     *
     * <p><b>只给用例用</b>：登记表是进程级的，用例之间必须互相隔离；
     * 生产代码调用它等于把守卫全部关掉。
     */
    public static void resetForTests() {
        REGISTRY.clear();
    }
}
