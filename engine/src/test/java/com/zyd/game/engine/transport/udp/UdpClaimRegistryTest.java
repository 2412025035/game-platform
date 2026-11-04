package com.zyd.game.engine.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry.Claim;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry.ClaimResult;

/**
 * {@link UdpClaimRegistry} 的<b>纯逻辑</b>用例（不绑端口、不起 Netty、不碰配置）。
 *
 * <p>
 * 这里守的是认领凭证的四条不变量，每一条都对应一种"不报错但很危险"的失效：
 * <ul>
 * <li><b>形状</b>：{@link UdpClaimRegistry#TOKEN_BYTES} 是 16 字节，且
 * {@link UdpClaimRegistry#CLAIM_FRAME_BYTES} = 长度前缀 + 类型 + 版本 + token
 * —— 两侧不一致的表现是"客户端一直收不到应答"，而两边都不报错；</li>
 * <li><b>一次性</b>：同一张凭证只有第一次认领成功。去掉
 * {@code AtomicBoolean.compareAndSet}（改成"读一下再写"）时
 * {@link #onlyOneOfManyConcurrentClaimsOfTheSameTokenSucceeds()} 会失败；</li>
 * <li><b>短时效</b>：超过 TTL 的凭证必须失效，且结果是 {@code EXPIRED} 而不是
 * {@code OK}；</li>
 * <li><b>归属</b>：认领成功时必须报出"这张凭证是发给哪条可靠会话的" —— 它是
 * "可靠通道断了要一起关 UDP 会话"与"这条 UDP 会话属于谁"的唯一依据；</li>
 * <li><b>签发会话没了票也失效</b>：可靠会话关闭后，它签发的、还没用掉的票必须<b>立刻</b>
 * 认领不上（判 {@code EXPIRED}）。判据由传输层注入（见
 * {@link UdpClaimRegistry#setReliableSessionLiveness}），所以这里能<b>不启引擎</b>就覆盖两条分支
 * （注入恒 false → 被拒；不注入 → 放行）。</li>
 * </ul>
 *
 * <p>
 * <b>为什么用真时间而不是可注入的时钟</b>：TTL 只有一个用途（"几秒内必须完成认领"），
 * 而注入时钟会给生产代码加一条"只有测试才走"的路径。这里用 1ms 的 TTL + 几毫秒等待来
 * 覆盖过期分支 —— 代价是用例有一个极小的时间依赖，收益是被测的就是真实那条路径。
 *
 * <p>
 * <b>并发约定</b>：除 {@link #onlyOneOfManyConcurrentClaimsOfTheSameTokenSucceeds()} 外都是
 * 单线程；那条用 {@link CountDownLatch} 让 N 个线程同时冲同一张凭证。
 */
public class UdpClaimRegistryTest {

    /** 认领帧的形状：{@code [4字节长度][1字节类型][1字节版本][16字节 token]}。 */
    @Test
    public void claimFrameShapeIsLengthPrefixPlusTypePlusVersionPlusToken() {
        assertEquals("凭证必须是 16 字节（协议里就是原始 16 字节，不是十六进制文本）",
                16, UdpClaimRegistry.TOKEN_BYTES);
        assertEquals("认领帧 = 4 字节长度 + 1 字节类型 + 1 字节版本 + 16 字节 token",
                22, UdpClaimRegistry.CLAIM_FRAME_BYTES);
    }

    /** 签发的凭证：16 字节，且每次都不同（同一会话连签两次也不能撞）。 */
    @Test
    public void issuedTokensAreSixteenBytesAndNeverRepeat() {
        UdpClaimRegistry registry = new UdpClaimRegistry(5000);
        SessionIdentifier session = new ProbeSession(7);

        byte[] first = registry.issue(session);
        byte[] second = registry.issue(session);

        assertEquals(UdpClaimRegistry.TOKEN_BYTES, first.length);
        assertEquals(UdpClaimRegistry.TOKEN_BYTES, second.length);
        assertFalse("两次签发的凭证不能相同（相同就意味着可预测）", java.util.Arrays.equals(first, second));
        assertEquals("两张未用的凭证都要在表里", 2, registry.ticketCount());
    }

    /**
     * 认领刚签发的凭证：成功，且报出签发时那条可靠会话的 id。
     * <p>
     * 这条同时守住"十六进制字符串作为 key 是双射"：若 {@code issue} 与 {@code claim}
     * 的转换不一致，同一个 token 会查不到自己，现象是<b>每次都 BAD_TOKEN</b>，
     * 而两端的字节看起来完全一样。
     */
    @Test
    public void claimingAFreshTokenSucceedsAndReportsTheReliableSession() {
        UdpClaimRegistry registry = new UdpClaimRegistry(5000);
        byte[] token = registry.issue(new ProbeSession(42));

        Claim claim = registry.claim(token);

        assertTrue("刚签发的凭证必须能认领成功，实际=" + claim.result(), claim.ok());
        assertEquals(ClaimResult.OK, claim.result());
        assertEquals("必须报出签发这张凭证的可靠会话", Integer.valueOf(42),
                claim.reliableSession().getSessionIdKey());
    }

    /** 一次性：同一张凭证第二次认领是 {@code ALREADY_USED}（不是 OK，也不是 BAD_TOKEN）。 */
    @Test
    public void claimingTheSameTokenTwiceReportsAlreadyUsed() {
        UdpClaimRegistry registry = new UdpClaimRegistry(5000);
        byte[] token = registry.issue(new ProbeSession(1));

        assertEquals(ClaimResult.OK, registry.claim(token).result());
        Claim second = registry.claim(token);

        assertEquals("第二次必须明确是「已用过」，而不是「不存在」 —— 客户端据此知道该重新申请凭证",
                ClaimResult.ALREADY_USED, second.result());
        assertNull(second.reliableSession());
    }

    /** 没签发过的、{@code null}、长度不对的：一律 {@code BAD_TOKEN}，<b>不抛</b>（这是外部输入）。 */
    @Test
    public void unknownOrMalformedTokensAreRejectedWithoutThrowing() {
        UdpClaimRegistry registry = new UdpClaimRegistry(5000);

        assertEquals(ClaimResult.BAD_TOKEN, registry.claim(new byte[UdpClaimRegistry.TOKEN_BYTES]).result());
        assertEquals(ClaimResult.BAD_TOKEN, registry.claim(null).result());
        assertEquals(ClaimResult.BAD_TOKEN, registry.claim(new byte[3]).result());
        assertEquals(ClaimResult.BAD_TOKEN, registry.claim(new byte[17]).result());
    }

    /** 短时效：超过 TTL 的凭证是 {@code EXPIRED}（客户端据此重新申请，而不是死循环重放）。 */
    @Test
    public void expiredTokensAreRejectedWithExpired() throws Exception {
        UdpClaimRegistry registry = new UdpClaimRegistry(1);
        byte[] token = registry.issue(new ProbeSession(9));

        Thread.sleep(20);

        assertEquals("超过 TTL 的凭证必须失效", ClaimResult.EXPIRED, registry.claim(token).result());
        assertEquals("判过期时要顺手把它从表里摘掉", 0, registry.ticketCount());
    }

    /**
     * 一次性必须是<b>原子</b>的：N 个线程同时认领同一张凭证，恰好一个成功。
     * <p>
     * <b>敏感性验证（1:1，实测）</b>：把 {@code Ticket.used} 换成普通 {@code boolean}
     * 并改成"先读再写"（{@code if (used) return ALREADY_USED; used = true;}）→
     * 本用例失败（多个线程同时读到 false，于是都拿到 OK）。
     */
    @Test
    public void onlyOneOfManyConcurrentClaimsOfTheSameTokenSucceeds() throws Exception {
        UdpClaimRegistry registry = new UdpClaimRegistry(5000);
        byte[] token = registry.issue(new ProbeSession(3));

        int threads = 16;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger okCount = new AtomicInteger();
        AtomicInteger alreadyUsedCount = new AtomicInteger();
        List<Thread> workers = new ArrayList<Thread>();
        for (int i = 0; i < threads; i++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    ClaimResult result = registry.claim(token).result();
                    if (result == ClaimResult.OK) {
                        okCount.incrementAndGet();
                    } else if (result == ClaimResult.ALREADY_USED) {
                        alreadyUsedCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
            workers.add(worker);
            worker.start();
        }
        start.countDown();
        assertTrue("并发认领必须在 10 秒内跑完", done.await(10, TimeUnit.SECONDS));
        for (Thread worker : workers) {
            worker.join(1000);
        }

        assertEquals("同一张凭证只能被认领一次，实际成功 " + okCount.get() + " 次", 1, okCount.get());
        assertEquals("其余线程都必须看到「已用过」", threads - 1, alreadyUsedCount.get());
    }

    /**
     * 过期条目会被清掉：阈值（256）之上的签发量必须让表回落，否则它是一张只增不减的表。
     * <p>
     * <b>为什么每次签发之间都要 sleep（2026-10-19 实测踩到）</b>：扫描只在
     * "表满（{@code size >= sweepThreshold}）"时发生；若那一刻表里<b>还没有</b>过期条目，
     * 它就什么也扫不掉、并把阈值翻倍（{@code sweepIfCrowded} 的"TTL 内签发量本身就超阈值"
     * 分支）。旧写法是"连发 300 次 + sleep 20ms + 再发 1 次"，它赌"300 次签发耗时超过 1ms" ——
     * 而 {@code SecureRandom.nextBytes} 在这台机器上快于 1ms 时，跨阈值那次扫不到东西、
     * 阈值变成 512，最后那次 issue 又不触发扫描，于是表里剩 301 条 → 断言失败。
     * 全量构建里失败、单独跑三次全绿，就是这个时序依赖的表现。
     * <p>
     * 现在改成"每签一张都睡过 TTL"，跨过阈值那一刻表里必然全是过期条目 —— 与机器快慢无关。
     * <b>敏感性</b>：删掉 {@code issue} 里的 {@code sweepIfCrowded} 调用，这里会剩 257 条。
     */
    @Test
    public void expiredTicketsAreSweptAwayOnceTheTableGrowsPastTheThreshold() throws Exception {
        UdpClaimRegistry registry = new UdpClaimRegistry(1);
        SessionIdentifier session = new ProbeSession(5);

        // 257 = 阈值（256）+ 1：第 257 次 issue 时 size 已到 256，这一次才真正触发扫描。
        for (int i = 0; i < 257; i++) {
            registry.issue(session);
            Thread.sleep(2);
        }

        assertTrue("过了阈值必须把过期条目扫掉，实际还剩 " + registry.ticketCount() + " 条",
                registry.ticketCount() < 256);
    }

    /** 凭证必须绑定到一条真实存在的可靠会话：传 {@code null} 是编程错误，必须响亮。 */
    @Test
    public void issuingWithoutAReliableSessionFailsLoudly() {
        UdpClaimRegistry registry = new UdpClaimRegistry(5000);
        try {
            registry.issue(null);
            fail("凭证必须绑定到一条可靠会话，否则认领成功之后没人能回答「这条 UDP 会话属于谁」");
        } catch (IllegalArgumentException e) {
            assertTrue("异常消息要指出是哪个参数：" + e.getMessage(),
                    e.getMessage().contains("reliableSession"));
        }
    }

    /**
     * <b>签发它的可靠会话已经关闭</b> → {@code EXPIRED}（并把票摘掉），而<b>不是</b>
     * {@code OK} 或 {@code ALREADY_USED}。
     * <p>
     * 这条守的是 D5 的另一半（"可靠通道断了，它签发的票也就作废"）：若放行，客户端会拿到一条
     * "看起来已验证、但第一个业务数据报就被丢"的 UDP 会话 —— 它只会看到消息静默丢失，
     * 而不知道要重新登录。
     * <p>
     * <b>为什么判 {@code EXPIRED} 而不是新开一个码</b>：客户端要做的动作与"票过期"完全相同
     * （重新登录拿新票）；新码只会让老客户端把它读成未知结果。
     * <p>
     * <b>敏感性验证（1:1，实测）</b>：去掉 {@code claim} 里的
     * {@code reliableSessionLiveness.test(...)} 那一句 → 本用例在"必须被拒"处失败。
     */
    @Test
    public void aTicketWhoseReliableSessionIsGoneIsRejectedWithExpired() {
        UdpClaimRegistry registry = new UdpClaimRegistry(5000);
        registry.setReliableSessionLiveness(session -> false);
        byte[] token = registry.issue(new ProbeSession(7));

        assertEquals("签发它的可靠会话已经没了，票必须失效（否则客户端拿到一条用不了的 UDP 会话）",
                ClaimResult.EXPIRED, registry.claim(token).result());
        assertEquals("判失效时要顺手把它从表里摘掉（它永远不会再变得可用）", 0, registry.ticketCount());
    }

    /**
     * 判据<b>没注入</b>时按"还在"处理（登记表是纯 token 表，不认识传输层）。
     * <p>
     * 这条同时说明"注入与否"的差别是可见的：上面那条用例注入恒 false 后立刻被拒，
     * 这里不注入就认领成功 —— 于是"注入点被删掉"这件事在用例层面是可观测的
     * （端到端那条由 {@code UdpSessionBindingTest} 守）。
     */
    @Test
    public void withoutALivenessProbeTicketsAreClaimable() {
        UdpClaimRegistry registry = new UdpClaimRegistry(5000);

        Claim claim = registry.claim(registry.issue(new ProbeSession(7)));

        assertTrue("没有注入判据时按「还在」处理，实际=" + claim.result(), claim.ok());
    }

    /** 注入 {@code null} 是编程错误：它想表达的"别检查了"是 fail-open 且完全不可见。 */
    @Test
    public void injectingANullLivenessProbeFailsLoudly() {
        UdpClaimRegistry registry = new UdpClaimRegistry(5000);
        try {
            registry.setReliableSessionLiveness(null);
            fail("传 null 想表达的是「别检查了」——那是 fail-open，必须响亮");
        } catch (IllegalArgumentException e) {
            assertTrue("异常消息要指出是哪个参数：" + e.getMessage(), e.getMessage().contains("liveness"));
        }
    }

    /** 非正数的 TTL 是配置错误（启动期已拦一次，这里是第二道闸门）。 */
    @Test
    public void nonPositiveTicketTtlIsRejected() {        try {
            new UdpClaimRegistry(0);
            fail("TTL 必须为正数");
        } catch (IllegalArgumentException e) {
            assertTrue("异常消息要带上实际取值：" + e.getMessage(), e.getMessage().contains("0"));
        }
    }

    /** 本用例的 TTL 取值与"过期"用例不同，确保读的是构造参数而不是某个写死的默认值。 */
    @Test
    public void ticketTtlComesFromTheConstructor() {
        assertEquals(1234, new UdpClaimRegistry(1234).ticketTtlMS());
        assertNotEquals(UdpConfig.DEFAULT_CLAIM_TIMEOUT_MS, new UdpClaimRegistry(1234).ticketTtlMS());
    }

    /**
     * 最小会话标识。
     * <p>
     * 测试树里没有现成的实现：{@code SessionImpl} 要 Netty {@code Channel}，
     * 而 {@code TransportManagerSendResponseTest} 里那个 {@code ProbeSession} 是私有的。
     * 本类只需要 {@code getSessionIdKey()}，其余方法给固定值。
     */
    private static final class ProbeSession implements SessionIdentifier {

        private final int sessionIdKey;

        private ProbeSession(int sessionIdKey) {
            this.sessionIdKey = sessionIdKey;
        }

        @Override
        public Integer getSessionIdKey() {
            return sessionIdKey;
        }

        @Override
        public long getRegisterTimeNS() {
            return 0;
        }

        @Override
        public String getIP() {
            return "127.0.0.1";
        }

        @Override
        public boolean identifierEquals(SessionIdentifier other) {
            return other != null && other.getSessionIdKey().equals(sessionIdKey);
        }

        @Override
        public String toString() {
            return "ProbeSession[sessionId=" + sessionIdKey + "]";
        }
    }

    /** 让"最小会话标识"这个前提可见：它不是 {@code null}，也确实被用到了。 */
    @Test
    public void probeSessionIsAUsableSessionIdentifier() {
        SessionIdentifier session = new ProbeSession(11);
        assertNotNull(session.getSessionIdKey());
        assertEquals(Integer.valueOf(11), session.getSessionIdKey());
    }
}
