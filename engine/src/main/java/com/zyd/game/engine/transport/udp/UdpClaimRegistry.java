package com.zyd.game.engine.transport.udp;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.api.session.SessionIdentifier;

/**
 * UDP 会话认领凭证的登记表：<b>签发</b>与<b>消费</b>的唯一真相。
 *
 * <h2>它解决的问题</h2>
 * UDP 会话由数据报的<b>源地址</b>建立（{@code UdpSessionManager.openSession}），
 * 从不经过任何"登录"路径 —— 所以它永远不是"已验证"的：既过不了
 * {@code CmdPbRequestListener} 的业务防线，又占着会话表直到空闲回收。
 * 本类给出一条安全路径：<b>可靠通道（TCP / WS）登录成功 → 签发一张凭证 →
 * UDP 首包拿它来认领</b>。
 *
 * <h2>凭证的形状与不变量</h2>
 * <ul>
 *   <li><b>16 字节随机值</b>（{@link #TOKEN_BYTES}），由 {@link SecureRandom} 生成
 *       —— 128 位，猜不到；</li>
 *   <li><b>一次性</b>：同一张凭证只有第一次 {@link #claim} 会返回 {@link ClaimResult#OK}
 *       （靠 {@link AtomicBoolean#compareAndSet}，不是"读一下再写"）；</li>
 *   <li><b>短时效</b>：超过 TTL（= {@code udp.claimTimeoutMS}）即失效。明文 UDP 上凭证
 *       可能被窃听，缩短它的价值窗口是主要的缓解手段；</li>
 *   <li><b>绑定到签发它的可靠会话</b>：认领成功时能回答"这条 UDP 会话属于谁"，
 *       也是"可靠通道断了要一起关 UDP 会话"的依据。绑定存的是<b>会话对象本身</b>
 *       （{@link SessionIdentifier}）而不是它的 id —— 见 {@link #reliableSessionLiveness}。</li>
 * </ul>
 *
 * <h2>为什么 key 用十六进制字符串</h2>
 * {@code byte[]} 没有值语义的 {@code equals/hashCode}，直接当 key 会让"同一个 token
 * 查不到自己"（现象是<b>每次都 BAD_TOKEN</b>，而两端字节看起来完全一样）。
 * {@link HexFormat}（JDK 17+）把 16 字节转成固定 32 个字符，转换是<b>双射</b>且无歧义。
 * 这条"双射"由用例守住（{@code claim} 必须认得 {@code issue} 刚发出的字节）。
 *
 * <h2>签发它的可靠会话已经没了：票也就作废（{@link #claim} 里判）</h2>
 * 判据由传输层在启动期注入（{@link #setReliableSessionLiveness}）：<b>"这条可靠会话还在不在"</b>。
 * 不这么做的两条错路：
 * <ul>
 *   <li><b>只在事件里作废票</b>（会话关闭事件）：事件走
 *       {@code SessionRequestLane.submitNonCritical}，<b>关服时允许丢弃</b> —— 丢了就 fail-open
 *       （离线期间拿旧票照样认领成功）；</li>
 *   <li><b>什么也不做、只靠 TTL</b>：那意味着"可靠通道已经断了"之后，最长还有一整个 TTL
 *       （默认 5 秒）能拿旧票认领出"看起来已验证"的 UDP 会话。</li>
 * </ul>
 * 现在这条判据是<b>每次 claim 时现查</b>（O(1)、不可能被丢），代价是登记表多了一个外部注入的
 * 判据 —— 它由 {@code TransportManager} 在启动期一处接线，并由端到端用例守住"接线真的生效"。
 *
 * <h2>并发约定</h2>
 * 全类无锁：{@link ConcurrentHashMap} 提供可见性与原子查找，一次性由 CAS 保证。
 * 同一张凭证被 N 个线程同时 {@code claim} 时<b>恰好一个</b>拿到 {@code OK}，其余拿到
 * {@link ClaimResult#ALREADY_USED} —— 这条由用例守住（不是靠"应该不会并发"）。
 *
 * <h2>过期条目什么时候被清掉</h2>
 * 唯一的写入点是 {@link #issue}，所以清理也挂在它上面：条目数达到阈值时顺手全扫一遍。
 * <b>不主动扫的好处</b>是"没有签发就没有垃圾"；<b>不主动扫的代价</b>是"过期但没被扫掉的
 * 凭证仍能被判定为 {@link ClaimResult#EXPIRED}，被扫掉之后同样的凭证会变成
 * {@link ClaimResult#BAD_TOKEN}"。这个差别只影响客户端看到的<b>原因码</b>
 * （两者都该重新登录），不影响"能不能认领"。
 *
 * @see UdpConfig#getClaimTimeoutMS()
 * @see com.zyd.game.engine.api.message.MessageTypes#UDP_CLAIM
 */
public class UdpClaimRegistry {

    /** 凭证的字节数（协议里就是 16 字节原始值，不是十六进制文本）。 */
    public static final int TOKEN_BYTES = 16;

    /**
     * 认领帧的总字节数：{@code [4字节长度][1字节类型][1字节版本][16字节 token]}。
     * <p>
     * <b>这条常量就是"独占一个数据报"这条约定的实现</b>：服务端靠"数据报长度 == 它"
     * 判断来的是不是认领帧。所以它必须与客户端组帧的那一侧严格一致 ——
     * 不一致的表现是"客户端一直收不到应答"（数据报被当普通帧解析或被整包丢弃），
     * 而两边都不会报错。
     */
    public static final int CLAIM_FRAME_BYTES =
            ConfigConst.MESSAGE_BYTE_NUM_SIZE + 2 + TOKEN_BYTES;

    /** 认领结果。取值与 {@code UDP_CLAIM_ACK} 的结果码一一对应（映射在协议层 {@link UdpClaimProtocol}）。 */
    public enum ClaimResult {
        /** 认领成功；此时 {@link Claim#reliableSession()} 是被认领的可靠会话。 */
        OK,
        /** 凭证不存在（从没签发过，或签发得太久已被清理）。 */
        BAD_TOKEN,
        /**
         * 凭证存在但已过期 —— 或者<b>签发它的可靠会话已经关闭</b>。
         * <p>
         * 后一种情况也归到这个码上，是因为<b>客户端要做的动作完全相同</b>：重新登录（拿一张
         * 新的票），而不是重放这一张。单独开一个码会让老客户端把"可靠通道断了"读成未知结果。
         */
        EXPIRED,
        /** 凭证已经用过（一次性）。 */
        ALREADY_USED,
        /**
         * 帧里的协议版本不是当前版本。
         * <p>
         * <b>为什么单独一个码而不是并进 {@code BAD_TOKEN}</b>：版本字节是给将来留的
         * （例如加 AEAD 握手材料）。若不校验它，一个发 v2 的客户端会被<b>按 v1 静默处理</b> ——
         * 那时"新客户端发的字段被当旧格式解析"，现象是"认领成功但后续全乱"。
         * 所以现在只有一个版本也要挡住，让将来加版本时的失败是<b>响亮</b>的。
         */
        BAD_VERSION,
    }

    /**
     * 一次认领的结果。
     *
     * @param result           结果码；不为 {@code null}
     * @param reliableSession  仅 {@link ClaimResult#OK} 时非 {@code null}，
     *                         指向签发这张凭证的可靠通道会话（<b>会话对象本身</b>，
     *                         调用方据此记下"这条 UDP 会话属于谁"）
     */
    public record Claim(ClaimResult result, SessionIdentifier reliableSession) {

        public boolean ok() {
            return result == ClaimResult.OK;
        }
    }

    /** 初始全扫阈值：条目数达到它就顺手清理过期条目。 */
    private static final int INITIAL_SWEEP_THRESHOLD = 256;

    /**
     * 全扫阈值的上限。
     * <p>
     * 必须有：阈值在"扫完仍超阈值"时会翻倍，而 {@code int} 翻倍到溢出会变成负数 ——
     * 那时 {@code size < sweepThreshold} 恒为 false，于是<b>每次 issue 都全扫</b>，
     * 高登录量下退化成 O(n²)。上限让"最坏情况"停在"每 4194304 次签发扫一遍"。
     */
    private static final int MAX_SWEEP_THRESHOLD = 1 << 22;

    private final SecureRandom random = new SecureRandom();
    private final int ticketTtlMS;
    private final long ticketTtlNS;
    private final ConcurrentHashMap<String, Ticket> tickets = new ConcurrentHashMap<String, Ticket>();

    /**
     * "这条可靠会话还在不在"的判据；由传输层在启动期注入
     * （{@code TransportManager} 用 {@code getSession(identifier) != null} 实现）。
     * <p>
     * <b>默认恒为"还在"</b>：登记表<b>不认识传输层</b>（它是纯 token 表，纯逻辑用例直接
     * {@code new} 它），所以没有注入时只能按"还在"处理。
     * <p>
     * <b>默认值的代价必须说清</b>：忘了注入 = 这条检查<b>静默消失</b>（fail-open，
     * 离线期间拿旧票仍能认领成功）。所以注入点只有一处
     * （{@code TransportManager._beforeExecuteOnce}），并且由
     * {@code UdpSessionBindingTest} 端到端守住"接线真的生效"。
     */
    private volatile Predicate<SessionIdentifier> reliableSessionLiveness = session -> true;

    /** 只在 {@link #issue} 里读写；多线程同时抬高只是让它涨得快一点，不影响正确性。 */
    private volatile int sweepThreshold = INITIAL_SWEEP_THRESHOLD;

    /**
     * @param ticketTtlMS 凭证有效期（毫秒），必须为正数 —— 取值来自
     *                    {@code udp.claimTimeoutMS}，非正数在启动期已被
     *                    {@code UdpNettyEngine} 拒绝，这里是第二道闸门
     */
    public UdpClaimRegistry(int ticketTtlMS) {
        if (ticketTtlMS <= 0) {
            throw new IllegalArgumentException("<UdpClaimRegistry> ticketTtlMS 必须为正数，实际=" + ticketTtlMS);
        }
        this.ticketTtlMS = ticketTtlMS;
        this.ticketTtlNS = TimeUnit.MILLISECONDS.toNanos(ticketTtlMS);
    }

    /** 凭证有效期（毫秒）；就是构造时传进来的 {@code udp.claimTimeoutMS}。 */
    public int ticketTtlMS() {
        return ticketTtlMS;
    }

    /** 当前登记的凭证数（含已用、已过期但还没被扫掉的）。给用例与排查用。 */
    public int ticketCount() {
        return tickets.size();
    }

    /**
     * 注入"这条可靠会话还在不在"的判据（<b>只由 {@code TransportManager} 在启动期调一次</b>）。
     * <p>
     * <b>为什么要注入而不是让登记表自己去查</b>：登记表是引擎级的纯 token 表，
     * 而"会话还在不在"只有传输层知道（会话表在各自的 {@code SessionManager} 里，且可能分布在
     * 多个端点/引擎上）。注入一个 {@link Predicate} 让依赖方向保持"传输层认识登记表、
     * 登记表不认识传输层"，同时纯逻辑用例仍能直接 {@code new} 它（不注入 = 恒为"还在"）。
     *
     * @param liveness 判据；传 {@code null} 会立刻失败（见方法体：静默失效比抛更难查）
     */
    public void setReliableSessionLiveness(Predicate<SessionIdentifier> liveness) {
        if (liveness == null) {
            // 传 null 想表达的通常是"别检查了"，但那是 fail-open 且完全不可见。
            // 要"不检查"就别调本方法（默认就是不检查）—— 于是"配了但没生效"不会发生。
            throw new IllegalArgumentException("<UdpClaimRegistry> liveness 不能为 null："
                    + "要关闭这条检查就不要调用本方法（默认就是不检查）。");
        }
        this.reliableSessionLiveness = liveness;
    }

    /**
     * 签发一张凭证。
     * <p>
     * 调用方是"业务登录成功"那条路径（{@code ServerContext.completeLogin}），
     * 拿到字节后由业务决定怎么编码进自己的登录响应。
     *
     * @param reliableSession 已完成登录的可靠通道会话；<b>不能为 {@code null}</b>
     * @return 16 字节凭证（每次调用都不同）
     * @throws IllegalArgumentException 会话为 {@code null}
     */
    public byte[] issue(SessionIdentifier reliableSession) {
        if (reliableSession == null) {
            // 必须响亮：凭证是"这条 UDP 会话属于谁"的唯一依据，没有它就等于签发了一张
            // 认领成功之后没人能回答归属的票 —— 那比"没有 UDP 认领"更危险。
            throw new IllegalArgumentException("<UdpClaimRegistry> reliableSession 不能为 null："
                    + "凭证必须绑定到一条已完成登录的可靠会话。");
        }
        long nowNS = System.nanoTime();
        sweepIfCrowded(nowNS);
        byte[] token = new byte[TOKEN_BYTES];
        random.nextBytes(token);
        // 存会话对象本身（不是它的 id）：claim 时要拿它问"你还在吗"，而按 id 现查表
        // 需要一个与签发时 registerTime 一致的标识符 —— 那正是这里存着的东西。
        tickets.put(HexFormat.of().formatHex(token), new Ticket(reliableSession, nowNS));
        return token;
    }

    /**
     * 消费一张凭证（认领）。
     * <p>
     * <b>成功时凭证立刻作废</b>（在返回之前就置了"已用"）。这是刻意的 fail-closed：
     * 若调用方随后因为别的原因没能把会话建起来（例如可靠会话已经不在了），
     * 那张凭证也<b>不会</b>被第二次使用 —— 客户端应该重新申请，而不是重放同一张票。
     * <p>
     * <b>签发它的可靠会话已经关闭时也判 {@link ClaimResult#EXPIRED}</b>（并把票摘掉）：
     * 那是"可靠通道断了要一起关 UDP 会话"的另一半 —— 若放行，客户端会拿到一条
     * "看起来已验证、但第一个业务数据报就被丢"的 UDP 会话，而它只会看到消息静默丢失。
     * 这个检查刻意放在"消费凭证"<b>之前</b>：会话都没了，这张票已经没有价值，
     * 不需要（也不应该）先把它烧掉再拒。
     *
     * @param token 客户端送来的 16 字节凭证；{@code null} / 长度不对一律按
     *              {@link ClaimResult#BAD_TOKEN} 处理（不抛：这是外部输入）
     * @return 认领结果；不为 {@code null}
     */
    public Claim claim(byte[] token) {
        if (token == null || token.length != TOKEN_BYTES) {
            return new Claim(ClaimResult.BAD_TOKEN, null);
        }
        String key = HexFormat.of().formatHex(token);
        Ticket ticket = tickets.get(key);
        if (ticket == null) {
            return new Claim(ClaimResult.BAD_TOKEN, null);
        }
        long nowNS = System.nanoTime();
        if (nowNS - ticket.issuedAtNS > ticketTtlNS) {
            tickets.remove(key, ticket);
            return new Claim(ClaimResult.EXPIRED, null);
        }
        if (!reliableSessionLiveness.test(ticket.reliableSession)) {
            // 判据由传输层注入（见 setReliableSessionLiveness）；没注入时恒为"还在"。
            tickets.remove(key, ticket);
            return new Claim(ClaimResult.EXPIRED, null);
        }
        if (!ticket.used.compareAndSet(false, true)) {
            return new Claim(ClaimResult.ALREADY_USED, null);
        }
        return new Claim(ClaimResult.OK, ticket.reliableSession);
    }

    /**
     * 条目数达到阈值时清理过期凭证，并在"扫完仍超阈值"时抬高阈值。
     * <p>
     * 抬高阈值是必要的：它意味着"TTL 内的签发量本身就超过了阈值"，此时若阈值不动，
     * 之后每一次 {@code issue} 都要全扫一遍，高登录量下退化成 O(n²)。
     * 抬高只影响"过期条目多久被回收"，不影响正确性（{@link #claim} 自己会判过期）。
     */
    private void sweepIfCrowded(long nowNS) {
        if (tickets.size() < sweepThreshold) {
            return;
        }
        tickets.values().removeIf(ticket -> nowNS - ticket.issuedAtNS > ticketTtlNS);
        int remaining = tickets.size();
        if (remaining >= sweepThreshold) {
            sweepThreshold = Math.min(MAX_SWEEP_THRESHOLD, Math.max(remaining * 2, sweepThreshold * 2));
        }
    }

    /**
     * 一张凭证。
     * <p>
     * {@code used} 是 {@link AtomicBoolean}：一次性判定必须是 CAS，不能"读一下再写"。
     * <p>
     * <b>{@code reliableSession} 为什么是会话对象而不是 id</b>：{@link #claim} 要拿它问
     * "这条可靠会话还在不在"，而判据（{@code TransportManager} 注入的那个）按
     * {@code SessionIdentifier} 的<b>值语义</b>匹配（id + 注册时间）—— 只存 id 就构造不出
     * 一个能匹配上的标识符。持有强引用的代价有界：条目最多活一个 TTL（默认 5 秒），
     * 而那条会话此刻刚登录、本来就在会话表里。
     */
    private static final class Ticket {

        final SessionIdentifier reliableSession;
        final long issuedAtNS;
        final AtomicBoolean used = new AtomicBoolean(false);

        Ticket(SessionIdentifier reliableSession, long issuedAtNS) {
            this.reliableSession = reliableSession;
            this.issuedAtNS = issuedAtNS;
        }
    }
}
