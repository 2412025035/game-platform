package com.zyd.game.windowbench.fleet.sworn;

import com.zyd.game.windowbench.client.GameServerConnection;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.client.TransportFactory;
import com.zyd.game.windowbench.client.TransportSelector;
import com.zyd.game.windowbench.fleet.AccountPool;
import com.zyd.game.windowbench.fleet.FleetConfig;
import com.zyd.game.windowbench.fleet.FleetMetrics;
import com.zyd.game.windowbench.fleet.VirtualPlayer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 账号<b>一次性养成</b>：把池里的号准备到"结义前提已生效、且当前不在队里"，然后退出（<b>不压测</b>）。
 *
 * <h2>为什么要有这一步</h2>
 * 后门养成（{@code 999_0} 加主公经验、{@code 999_4} 跳主线）的<b>响应回来了</b>，
 * 不代表服务端的<b>业务开放判定</b>已经能看到它 —— 实测 30 个玩家并发时每次都有 2~4 个在
 * {@code 80_2} 上收到 {@code 176012 BUSINESS_NOT_OPEN}，60 个玩家时中途退出 13~21 人。
 * 于是每一轮都被判成"前提类退化"，放大到 200/300 只会得到一堆不能用的数字。
 *
 * <p>把"等前提生效"挪到压测之前：养成 → 建队验证前提真的生效 → 退队留下干净状态。
 * 之后压测用 {@code sworn-read}（不走后门）就不会再撞 {@code 176012}。
 * 这与 {@code --provision} 是同一类动作：<b>准备</b>，不是测量。
 *
 * <h2>并发约定</h2>
 * 每个账号一条独立连接、独立线程，线程数 = {@code maxConcurrentLogins}（默认 8）——
 * 顺带复用了那个已经调过的"登录在途上限"：登录吞吐不随并发扩展（实测 8 并发时约 5~7 个/秒，
 * 抬到 24 反而更慢），所以这里也不该开更大。
 *
 * <h2>失败可见</h2>
 * 任何账号养成失败都会被收集成"账号 → 原因"而不是静默跳过：
 * 漏养成的号会在压测里表现为 {@code 176012} 中途退出，那时已经看不出根因了。
 * 失败原因里带上账号 —— 这里是<b>准备步骤</b>，逐账号可见正是想要的（与压测报告相反，
 * 那里要求去重键跨玩家稳定，所以账号只进日志）。
 */
public final class AccountQualifier implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger(AccountQualifier.class);

    /**
     * 等"业务开放"生效的预算（毫秒）—— <b>一次性准备</b>用的那一档。
     * <p>
     * 比压测运行期的 {@code SwornTeamOps.OPEN_WAIT_BUDGET_MILLIS}（10 秒）宽得多：
     * 这是一次性准备，多等 50 秒只影响准备耗时；而等不够的代价是这一批号白养成，
     * 压测里再撞一次 {@code 176012}。宁可慢，不要漏。
     * <p>
     * 两个预算不是"同一件事写了两份"：等待的<b>实现只有一处</b>
     * （{@code SwornTeamOps.awaitBusinessOpen(player, budgetMillis)}），
     * 这里只是给"准备阶段"这个场景选了一个不同的取舍。
     */
    public static final long OPEN_WAIT_BUDGET_MILLIS = 60_000L;

    private final FleetConfig config;
    private final PbCodec codec;
    private final TransportFactory transportFactory;

    /**
     * @param config 目标地址、zoneId、客户端版本、请求超时都取自这里（与压测完全一致，
     *               否则会出现"准备时能通、压测时连不上"这类无法解释的差异）
     * @param codec  业务编解码
     */
    public AccountQualifier(FleetConfig config, PbCodec codec) throws Exception {
        this.config = config;
        this.codec = codec;
        this.transportFactory = TransportSelector.create(config.transport(),
                TransportSelector.parseUri(config.targetUri()), config.ioThreads(), config.loginTimeout());
    }

    /**
     * 逐个养成给定账号。
     *
     * @param accounts 账号名列表（通常来自 {@link AccountPool#acquireOrder(int)} ——
     *                 下一轮压测真正会拿到的那批）
     * @return 养成结果：成功数、失败原因（按账号）
     */
    public Result qualify(List<String> accounts) throws InterruptedException {
        Instant startedAt = Instant.now();
        AtomicInteger ok = new AtomicInteger();
        Map<String, String> failures = new ConcurrentHashMap<>();
        CountDownLatch done = new CountDownLatch(accounts.size());
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, config.maxConcurrentLogins()));
        try {
            for (String account : accounts) {
                pool.execute(() -> {
                    try {
                        qualifyOne(account);
                        ok.incrementAndGet();
                    } catch (Exception e) {
                        // 不静默跳过：漏一个号 = 压测里多一个 176012 中途退出，那时查不到根因。
                        failures.put(account, describe(e));
                        LOG.warn("养成失败：account={}，原因={}", account, describe(e));
                    } finally {
                        done.countDown();
                    }
                });
            }
            done.await();
        } finally {
            pool.shutdownNow();
        }
        return new Result(accounts.size(), ok.get(), failures, Duration.between(startedAt, Instant.now()));
    }

    private void qualifyOne(String account) throws Exception {
        GameServerConnection connection = GameServerConnection.open(transportFactory);
        VirtualPlayer player = null;
        try {
            // 每个账号一份独立的 FleetMetrics：准备步骤的请求不该混进任何压测口径，
            // 而 VirtualPlayer 的构造要求一个 metrics。用完即弃。
            // 序号固定传 0：养成不属于任何一次舰队压测，也不参与多玩家交互编排
            // （这里是"一个号一个号地养"，没有分组概念）。
            player = new VirtualPlayer(codec, connection, new FleetMetrics(), account, 0,
                    config.zoneId(), config.clientVersion(), config.requestTimeout());
            player.login();
            SwornTeamOps.qualifyAccount(player, OPEN_WAIT_BUDGET_MILLIS);
        } finally {
            if (player != null) {
                closeQuietly(player);
            } else {
                // 构造都没成功（例如编解码器不匹配）时连接还开着，必须关掉，
                // 否则服务端那边的半截会话会挂到下一次登录，表现为"被抢先登录"。
                closeQuietly(connection);
            }
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception ignored) {
            // 关闭失败不影响结果：连接很快会被对端或 GC 收走，
            // 而这里抛出去只会掩盖真正的养成失败原因。
        }
    }

    private static String describe(Throwable cause) {
        Throwable root = cause;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return root.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    @Override
    public void close() {
        transportFactory.close();
    }

    /**
     * 养成结果。
     *
     * @param total    本次要养成的账号数
     * @param succeeded 成功的账号数
     * @param failures 失败的账号 → 原因（可能为空）
     * @param elapsed  耗时
     */
    public record Result(int total, int succeeded, Map<String, String> failures, Duration elapsed) {

        /** 是否全部成功。 */
        public boolean allSucceeded() {
            return failures.isEmpty() && succeeded == total;
        }

        /**
         * 人可读的一行汇总。
         * <p>
         * 失败原因按账号排序输出：{@code ConcurrentHashMap} 的顺序不稳定，
         * 而"同一批号两次准备给出不同的报告"会让人怀疑是准备本身不稳定。
         */
        public String summary() {
            StringBuilder sb = new StringBuilder();
            sb.append("账号养成：成功 ").append(succeeded).append(" / ").append(total)
                    .append("，耗时 ").append(elapsed.toSeconds()).append(" 秒");
            if (!failures.isEmpty()) {
                sb.append("；失败 ").append(failures.size()).append(" 个：\n");
                List<String> names = new ArrayList<>(failures.keySet());
                Collections.sort(names);
                for (String name : names) {
                    sb.append("  - ").append(name).append(" → ").append(failures.get(name)).append('\n');
                }
            }
            return sb.toString();
        }
    }
}
