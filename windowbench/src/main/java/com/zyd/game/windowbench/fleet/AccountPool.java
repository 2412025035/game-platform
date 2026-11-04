package com.zyd.game.windowbench.fleet;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>账号池</b>：把"每轮新建 N 个一次性账号"改成"从一批固定账号里取用、用完归还"。
 *
 * <h2>定位</h2>
 * 对外 API（{@link #open} / {@link #ensureSize} / {@link #acquire} / {@link #release}），
 * 供 {@link PlayerFleet} 在一轮压测里给每个虚拟玩家发一个账号。状态持久化在一个 TSV 文件里，
 * 所以账号身份跨进程、跨轮次稳定 —— 这是它与
 * {@code FleetConfig.accountOf(index, runTag)}（每轮拼一个新名字）的<b>唯一</b>区别，
 * 但这一条区别决定了服务端看到的是"100 个新玩家第一次进游戏"还是"100 个老玩家上线"，
 * 登录阶段要下发的初始化数据完全不同。
 *
 * <h2>为什么要有它（实测踩到的两个问题）</h2>
 * <ol>
 *   <li><b>登录风暴</b>：每轮新账号会触发服务端的完整新手初始化（{@code registerJob}、
 *       大量 {@code 1_A} / {@code 32_A} / {@code 9_D} 下发、后门养成……），100 个并发新账号
 *       直接把服务端的登录限流打满，回 {@code 2056 登录繁忙}。</li>
 *   <li><b>自我顶号</b>：登录超时后的重试会用同一个账号再登一次 —— 第一次其实已经在服务端成功了，
 *       于是第二次把第一次顶下线，服务端回 {@code 2006 被抢先登录，请重试}
 *       （2026-09-22 的 100 玩家档实测里，这是主要失败原因）。</li>
 * </ol>
 * 本类用两条规则同时消掉它们：<b>同一个账号同一时刻只发给一个玩家</b>（杜绝重名碰撞），
 * 加上 {@link #acquire(Duration, long)} 的<b>冷却期</b>（归还后 {@code cooldown} 内不再发放，
 * 等服务端那边的会话真正清掉，避免"上一轮的会话还在，这次登录被顶"）。
 *
 * <h2>并发约定</h2>
 * {@link PlayerFleet} 里每个虚拟玩家是一条虚拟线程，取号与归还会并发调进来。
 * 用一把 {@link ReentrantLock} 串行化"选号 + 标记占用 + 落盘"这一个临界区 ——
 * 互斥的是 <b>{@link #acquire} 与 {@link #release} 两条路径</b>，
 * 它们都要改 {@link #leased} 与 {@link #lastUsedAtMs}，
 * 不加锁会出现"两个玩家拿到同一个号"（然后其中一个被服务端顶下线）。
 * 为什么不用 {@code synchronized}：本工程约定模块内禁止 {@code synchronized}，
 * 需要互斥一律用显式锁，并在注释里写清互斥的是哪两条路径。
 *
 * <h2>持久化与失败语义</h2>
 * 每次状态变化都<b>原子写</b>（先写 {@code .tmp} 再 move）——
 * 进程被杀时池文件要么是改前的、要么是改后的，不会出现半个账号。
 * 落盘失败不吞：直接抛 {@link UncheckedIOException} 让这一轮失败，
 * 因为"池文件写坏"的后果是下一轮把还在用的账号当空闲发出去，
 * 那会以 {@code 2006} 的形式污染下一轮的结论 —— 宁可当场失败。
 */
public final class AccountPool implements AutoCloseable {

    /** 池文件里的注释行前缀。 */
    private static final char COMMENT = '#';

    /**
     * 池文件表头（写在文件开头，方便手工查看时知道列含义）。
     * <p>
     * 列含义只写在这里一处：账号、最后归还时刻（epoch ms，从未发放过写 {@code never}）、
     * 累计发放次数。第三列只用于排查，不影响发放策略。
     */
    private static final String HEADER = "# 账号池（windowbench）：account\tlastUsedAtEpochMs\tuseCount\n"
            + "# 同一账号同一时刻只发给一个玩家；归还后需过冷却期才再次发放（防 2006 自我顶号）。\n"
            + "# 由 AccountPool 读写，手工编辑请保持三列（tab 分隔）。\n";

    /** "从未发放过"的哨兵值：不能用 0，因为 0 是 1970 年，会被冷却期当成"很久以前"。 */
    private static final long NEVER = Long.MIN_VALUE;

    private final Path file;
    private final ReentrantLock lock = new ReentrantLock();

    /** 账号 → 最后一次归还时刻（epoch ms）。首次发放前为 {@link #NEVER}。 */
    private final Map<String, Long> lastUsedAtMs = new HashMap<>();

    /** 账号 → 累计发放次数（只用于留底排查，不影响发放策略）。 */
    private final Map<String, Integer> useCounts = new HashMap<>();

    /** 当前已发放未归还的账号。 */
    private final Set<String> leased = new LinkedHashSet<>();

    private AccountPool(Path file) {
        this.file = file;
    }

    /**
     * 打开（必要时创建）池文件。文件已存在时原样读入，不覆盖已有账号。
     *
     * @param file 池文件路径（TSV 三列，格式见 {@link #HEADER}）
     * @throws UncheckedIOException 读写失败。这是"必须当场失败"的一类，理由见类注释
     */
    public static AccountPool open(Path file) {
        AccountPool pool = new AccountPool(file);
        pool.load();
        return pool;
    }

    /**
     * 保证池里至少有 {@code count} 个该前缀的账号（幂等：已存在的名字跳过）。
     * <p>
     * 命名 {@code prefix-000001} 起顺序递增，<b>不带 runTag</b> ——
     * 账号身份必须跨轮次稳定，否则就退回"每轮新建账号"的老路了。
     * <p>
     * 参数是"至少要有这么多"而不是"新增这么多"：用法通常是
     * {@code --provision=200}，反复执行也不会把池越堆越大。
     *
     * @param prefix 账号前缀
     * @param count  池里该前缀的账号数下限
     * @return 本次实际新增的账号数
     */
    public int ensureSize(String prefix, int count) {
        lock.lock();
        try {
            int added = 0;
            // existing(prefix) 把新加的也数进去了（它们已经在 lastUsedAtMs 里），
            // 所以这里不能再加 added —— 否则条件被重复计算，补出来的号会少一半。
            for (int seq = 1; existing(prefix) < count; seq++) {
                String candidate = String.format(Locale.ROOT, "%s-%06d", prefix, seq);
                if (lastUsedAtMs.containsKey(candidate)) {
                    continue;
                }
                lastUsedAtMs.put(candidate, NEVER);
                useCounts.put(candidate, 0);
                added++;
            }
            if (added > 0) {
                persist();
            }
            return added;
        } finally {
            lock.unlock();
        }
    }

    private int existing(String prefix) {
        int n = 0;
        for (String account : lastUsedAtMs.keySet()) {
            if (account.startsWith(prefix + "-")) {
                n++;
            }
        }
        return n;
    }

    /**
     * 取一个空闲账号。
     * <p>
     * 发放顺序是<b>最久未用优先</b>：让刚归还的账号多歇一会儿，冷却期更容易满足，
     * 于是"池里 100 个号跑两轮 100 玩家"不需要准备 200 个号。
     * 同一账号同一时刻只会发给一个玩家 —— 这由本方法与 {@link #release} 在同一把
     * {@link #lock} 下互斥保证（不加锁会出现两个玩家拿到同一个号，
     * 其中一个被服务端顶下线，报出来的却像服务端故障）。
     *
     * @param cooldown 归还后多久才可再次发放（防上一轮的会话还挂在服务端）
     * @param now      当前时刻（epoch ms），由调用方给出以便测试注入
     * @return 空闲账号；池里没有可用账号时返回 {@code Optional.empty()}。
     *         <b>不</b>在这里静默造新号 —— 造新号就等于退回登录风暴的老路，
     *         而且"号不够"是配置问题，必须在报告里看得见
     */
    public Optional<String> acquire(Duration cooldown, long now) {
        lock.lock();
        try {
            String best = null;
            long bestLastUsed = 0;
            for (Map.Entry<String, Long> entry : lastUsedAtMs.entrySet()) {
                String account = entry.getKey();
                if (leased.contains(account)) {
                    continue;
                }
                long lastUsed = entry.getValue();
                if (lastUsed != NEVER && now - lastUsed < cooldown.toMillis()) {
                    continue;
                }
                if (best == null || lastUsed < bestLastUsed) {
                    best = account;
                    bestLastUsed = lastUsed;
                }
            }
            if (best == null) {
                return Optional.empty();
            }
            leased.add(best);
            useCounts.merge(best, 1, Integer::sum);
            return Optional.of(best);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 归还账号并把"最后使用时刻"记成现在。
     * <p>
     * 无论玩家跑成功还是中途失败都必须归还（由调用方的 {@code finally} 保证），
     * 否则这个号就永久漏掉了 —— 池会越用越小，最后表现为"取不到账号"。
     *
     * @param account 账号名（没借出过的账号会被忽略，方便 {@code finally} 无条件调用）
     * @param now     当前时刻（epoch ms）
     */
    public void release(String account, long now) {
        if (account == null) {
            return;
        }
        lock.lock();
        try {
            if (!leased.remove(account)) {
                return;
            }
            lastUsedAtMs.put(account, now);
            persist();
        } finally {
            lock.unlock();
        }
    }

    /** 池里的账号总数（含已借出）。 */
    public int size() {
        lock.lock();
        try {
            return lastUsedAtMs.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 按<b>发放顺序</b>取前 {@code limit} 个账号：与 {@link #acquire} 同序
     * （{@link #NEVER} 在最前，其后按最后使用时刻升序）。
     * <p>
     * 为什么要有它，而不是"按账号名排序取前 N 个"：养成是"为下一轮压测做准备"，
     * 而下一轮真正拿到的是<b>发放顺序</b>里的前 N 个。实测踩到（2026-09-22）：
     * 按名养成了前 60 个（{@code swpool-000001..000060}），而池里下一个要发的是第 261~272 号 ——
     * 养成的号和压测用的号<b>完全没有交集</b>，于是 176012 一个都没少。
     * <p>
     * 刻意<b>不</b>过滤冷却期：冷却期是"跑的那一刻"才算的，而养成发生在压测之前，
     * 等压测开始时早就过了冷却。过滤它会让"该养成的号"随调用时刻漂移，反而不可复现。
     *
     * @param limit 取几个；超过池容量时返回全部
     */
    public java.util.List<String> acquireOrder(int limit) {
        lock.lock();
        try {
            java.util.List<String> out = new java.util.ArrayList<>(lastUsedAtMs.keySet());
            out.sort(java.util.Comparator.comparingLong(lastUsedAtMs::get));
            return new java.util.ArrayList<>(out.subList(0, Math.min(limit, out.size())));
        } finally {
            lock.unlock();
        }
    }

    /** 当前已借出未归还的账号数。 */    public int leasedCount() {
        lock.lock();
        try {
            return leased.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 池文件路径（供报告留底：读报告的人要知道这一轮的号从哪来）。
     */
    public Path file() {
        return file;
    }

    /**
     * 收尾：把<b>仍然借出</b>的账号记成"现在还在用"并落盘。
     * <p>
     * 为什么不是"全部标成空闲"：玩家中途失败、或者压测进程被强杀时，
     * 那个账号的服务端会话可能还活着。下一轮如果立刻把它发出去，就会撞
     * {@code 2006 被抢先登录}。记成"刚刚用过"之后，冷却期会自然把它挡在外面 ——
     * 也就是"宁可这一轮少一个号，也不要下一轮被顶号污染"。
     */
    @Override
    public void close() {
        lock.lock();
        try {
            long now = System.currentTimeMillis();
            for (String account : leased) {
                lastUsedAtMs.put(account, now);
            }
            leased.clear();
            persist();
        } finally {
            lock.unlock();
        }
    }

    private void load() {
        lock.lock();
        try {
            if (!Files.isRegularFile(file)) {
                persist();
                return;
            }
            List<String> lines;
            try {
                lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException("读账号池文件失败: " + file.toAbsolutePath(), e);
            }
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.charAt(0) == COMMENT) {
                    continue;
                }
                String[] parts = trimmed.split("\t");
                if (parts.length < 3) {
                    throw new IllegalStateException("账号池文件格式不对（应是 account \\t lastUsedAtEpochMs \\t useCount 三列）: "
                            + file.toAbsolutePath() + " → '" + trimmed + "'");
                }
                String account = parts[0].trim();
                long lastUsed = "never".equals(parts[1].trim()) ? NEVER : Long.parseLong(parts[1].trim());
                int useCount = Integer.parseInt(parts[2].trim());
                lastUsedAtMs.put(account, lastUsed);
                useCounts.put(account, useCount);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 原子写：先写 {@code .tmp} 再 move。
     * <p>
     * 不这么做的话，进程被杀时池文件可能是半个文件 —— 下一轮读进来只剩一半账号，
     * 于是"取不到账号"，而真正的账号其实还在。
     */
    private void persist() {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            StringBuilder out = new StringBuilder(HEADER);
            // 按号排序输出：HashMap 的顺序虽然稳定但看起来随机，人工查看时
            // "第 137 号在不在池里"要通读一遍；排序之后还能让文件 diff 稳定（留底要能对比）。
            List<String> accounts = new ArrayList<>(lastUsedAtMs.keySet());
            Collections.sort(accounts);
            for (String account : accounts) {
                long lastUsed = lastUsedAtMs.get(account);
                out.append(account).append('\t')
                        .append(lastUsed == NEVER ? "never" : String.valueOf(lastUsed)).append('\t')
                        .append(useCounts.getOrDefault(account, 0)).append('\n');
            }
            Files.write(tmp, out.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("写账号池文件失败: " + file.toAbsolutePath()
                    + "（池文件写坏会让下一轮把还在用的账号当空闲发出去，表现为 2006 自我顶号，所以当场失败）", e);
        }
    }

    /**
     * 池文件的统计摘要（进报告：读的人要知道号够不够、用了多少次）。
     */
    public String summary() {
        lock.lock();
        try {
            long uses = 0;
            for (int count : useCounts.values()) {
                uses += count;
            }
            return "账号池 " + file.toAbsolutePath() + "：共 " + lastUsedAtMs.size()
                    + " 个号，当前借出 " + leased.size() + " 个，累计发放 " + uses + " 次";
        } finally {
            lock.unlock();
        }
    }
}
