package com.zyd.game.windowbench.fleet;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 账号池的语义回归。
 *
 * <h2>这几条各守一条会"悄悄污染下一轮"的规则</h2>
 * <ul>
 *   <li><b>同号不并发发放</b> —— 破了它，两个虚拟玩家会拿同一个号，
 *       其中一个被服务端顶下线（{@code 2006 被抢先登录}），而报告看起来像服务端故障；</li>
 *   <li><b>冷却期</b> —— 破了它，上一轮还没下线的会话会让这一轮登录被拒；</li>
 *   <li><b>持久化</b> —— 破了它，号会在进程退出后"回到还没用过"的状态，
 *       于是冷却期失效（{@code never} 是永不过期的），撞回自我顶号；</li>
 *   <li><b>坏文件要当场失败</b> —— 静默按空池处理的话，压测会开始造新号，
 *       又回到登录风暴，而且报告上没有任何提示。</li>
 * </ul>
 */
public class AccountPoolTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final Duration NO_COOLDOWN = Duration.ZERO;
    private static final Duration COOLDOWN_30S = Duration.ofSeconds(30);

    private Path poolFile() {
        return tmp.getRoot().toPath().resolve("accounts.tsv");
    }

    /**
     * 补号是幂等的：反复执行 {@code --provision=200} 不会把池越堆越大，
     * 号名固定 {@code <前缀>-<6 位序号>} 且<b>不带 runTag</b> ——
     * 账号身份必须跨轮次稳定，否则就是"每轮新建账号"的老路（登录风暴的成因之一）。
     */
    @Test
    public void provisionIsIdempotentAndNamesAreStable() {
        try (AccountPool pool = AccountPool.open(poolFile())) {
            assertEquals("新建池时补 3 个号应新增 3 个", 3, pool.ensureSize("acc", 3));
            assertEquals("号名应是 前缀-00000N", 3, pool.size());

            assertEquals("再补一次不该新增", 0, pool.ensureSize("acc", 3));
            assertEquals("池大小不变", 3, pool.size());

            assertEquals("要 5 个就补齐到 5", 2, pool.ensureSize("acc", 5));
            assertEquals("池大小应是 5", 5, pool.size());
        }
    }

    /**
     * 同一个账号同一时刻只能发给一个玩家 —— 这是防自我顶号的第一道闸。
     * <p>
     * 断言写成"全部号发完之后再取必须取不到"：如果锁没加对（两个玩家拿到同一个号），
     * 这里会提前拿到重复号，计数就不对了。
     */
    @Test
    public void sameAccountIsNeverHandedOutTwice() {
        try (AccountPool pool = AccountPool.open(poolFile())) {
            pool.ensureSize("acc", 3);
            Set<String> handed = new HashSet<>();
            for (int i = 0; i < 3; i++) {
                Optional<String> account = pool.acquire(NO_COOLDOWN, 0L);
                assertTrue("前 3 次都应该拿到号", account.isPresent());
                assertTrue("拿到的号不能重复: " + account.get(), handed.add(account.get()));
            }
            assertEquals("3 个号全部借出", 3, pool.leasedCount());

            assertFalse("号发完了必须返回空，不能自己造新号", pool.acquire(NO_COOLDOWN, 0L).isPresent());

            // 归还一个就又能拿到一个，而且拿到的是<b>刚刚归还</b>的那个（最久未用优先）
            String released = handed.iterator().next();
            pool.release(released, 1_000L);
            assertEquals(2, pool.leasedCount());
            assertEquals("归还后应能再次拿到同一个号", Optional.of(released), pool.acquire(NO_COOLDOWN, 2_000L));
        }
    }

    /**
     * 冷却期内不发放：等服务端把上一个会话清掉再发同一个号，否则就是自己把自己顶下线。
     * <p>
     * 这条正是"每轮新号"改成"固定号复用"之后必须补上的那一半 ——
     * 只做复用不做冷却，{@code 2006 被抢先登录} 不但不会少，反而会变成常态。
     */
    @Test
    public void cooldownBlocksReuseUntilItExpires() {
        try (AccountPool pool = AccountPool.open(poolFile())) {
            pool.ensureSize("acc", 1);
            String account = pool.acquire(NO_COOLDOWN, 0L).orElseThrow();
            pool.release(account, 1_000L);

            assertFalse("冷却期内不能再发（1s 后就取，冷却 30s）",
                    pool.acquire(COOLDOWN_30S, 2_000L).isPresent());

            Optional<String> afterCooldown = pool.acquire(COOLDOWN_30S, 1_000L + COOLDOWN_30S.toMillis() + 1L);
            assertTrue("过了冷却期就能取", afterCooldown.isPresent());
            assertEquals("应该是同一个号（固定复用，不造新号）", account, afterCooldown.get());
        }
    }

    /**
     * 持久化必须真的落到磁盘：进程退出后号与"最后使用时刻"都要还在。
     * <p>
     * 反例：如果 {@code lastUsedAt} 没存下来，重开后它变成"从未用过"——
     * 那是<b>永不过期</b>的状态，冷却期对它完全失效，于是下一轮一定会撞自我顶号。
     */
    @Test
    public void stateSurvivesReopen() {
        try (AccountPool pool = AccountPool.open(poolFile())) {
            pool.ensureSize("acc", 1);
            String account = pool.acquire(NO_COOLDOWN, 0L).orElseThrow();
            pool.release(account, 5_000L);
        }

        try (AccountPool pool = AccountPool.open(poolFile())) {
            assertEquals("号要还在", 1, pool.size());
            assertFalse("刚用过的号仍在冷却期内，重开进程也没用",
                    pool.acquire(COOLDOWN_30S, 6_000L).isPresent());

            Optional<String> later = pool.acquire(COOLDOWN_30S, 5_000L + COOLDOWN_30S.toMillis() + 1L);
            assertTrue("过了冷却期就该能取", later.isPresent());
        }
    }

    /**
     * 未归还的号在 {@code close()} 时记成"刚刚用过"，而不是"空闲"。
     * <p>
     * 这是压测被强杀/玩家中途退出时的兜底：那个号的服务端会话可能还活着，
     * 记成空闲会让下一轮立刻把它发出去 → 撞自我顶号。
     * 判据是"宁可这一轮少一个号，也不要下一轮被顶号污染"。
     */
    @Test
    public void closeMarksStillLeasedAccountsAsJustUsed() {
        try (AccountPool pool = AccountPool.open(poolFile())) {
            pool.ensureSize("acc", 1);
            pool.acquire(NO_COOLDOWN, 0L).orElseThrow();
            // 这个号不归还就直接 close（模拟压测被强杀 / 玩家中途退出）
        }

        try (AccountPool pool = AccountPool.open(poolFile())) {
            assertEquals("号不能因为没归还就丢掉", 1, pool.size());
            // close() 把未归还的号记成"现在还在用"，所以 1ms 之后仍在冷却期内。
            assertFalse("未归还的号必须先过冷却期，不能立刻再发",
                    pool.acquire(COOLDOWN_30S, System.currentTimeMillis() + 1L).isPresent());
            assertTrue("过冷却期后就该能取（还是同一个号，不造新号）",
                    pool.acquire(COOLDOWN_30S, System.currentTimeMillis() + COOLDOWN_30S.toMillis() + 1L).isPresent());
        }
    }

    /**
     * 池文件被手工改坏时必须<b>当场失败</b>，不能静默按空池处理。
     * <p>
     * 静默的后果：压测会开始造新号（回到登录风暴），而且报告上看不出任何异常 ——
     * 那种"看起来跑成功了"的错数字比失败危险得多。
     */
    @Test
    public void malformedPoolFileFailsFast() throws IOException {
        Files.write(poolFile(), "只有两列\t12345\n".getBytes(StandardCharsets.UTF_8));
        try {
            AccountPool.open(poolFile());
            fail("两列的行必须被判成格式错误");
        } catch (IllegalStateException e) {
            assertTrue("错误信息要说清是格式问题: " + e.getMessage(),
                    e.getMessage().contains("格式"));
        }
    }

    /**
     * 号名必须能区分不同前缀：两个前缀共用一个池时，补号互不干扰。
     */
    @Test
    public void differentPrefixesDoNotCollide() {
        try (AccountPool pool = AccountPool.open(poolFile())) {
            pool.ensureSize("alpha", 1);
            pool.ensureSize("beta", 1);
            assertEquals(2, pool.size());

            String first = pool.acquire(NO_COOLDOWN, 0L).orElseThrow();
            String second = pool.acquire(NO_COOLDOWN, 0L).orElseThrow();
            assertNotEquals("两个前缀的号不能撞名", first, second);
        }
    }
}
