package com.zyd.game.engine.transport.tools;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.message.Response;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.session.ISessionManager;
import com.zyd.game.engine.session.SessionImpl;
import com.zyd.game.engine.session.SessionManager;
import com.zyd.game.engine.transport.AbstractTransportEngine;
import com.zyd.game.engine.transport.TransportManager;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;

import io.netty.buffer.ByteBuf;

/**
 * <b>扇出成本诊断</b>：一次 {@code sendResponse(resp, N 个收件人)} 在调用方线程上花多久，按人数分档。
 *
 * <h2>为什么要有这个数</h2>
 * "一个房间推一帧给 100 人"是帧同步的常见形状。它的成本分两段：
 * <b>一次序列化</b>（{@code Response.getData(N)}，已由 {@code ResponseFanOutTest} 守住）+ <b>逐人写出</b>
 * （每人一次会话查表 + 一次 channel 写）。前者与人数无关，后者<b>线性</b>增长 ——
 * 房间人数上限该定多少，取决于这个线性系数，而不是"感觉 100 人差不多"。
 *
 * <h2>它量什么、不量什么</h2>
 * <ul>
 *   <li><b>量</b>：调用方线程上 {@code sendResponse} 的<b>返回耗时</b>（含序列化 + 逐人入队）。
 *       TCP 上写出是异步入队的，所以这里<b>不含</b>内核发送时间 —— 这正是"房间 actor 的时间片被占用多久"
 *       的那个量（房间 actor 关心的就是它自己的消息体耗时）。</li>
 *   <li><b>不量</b>：真实吞吐上限（那要看对端消费速度与 TCP 窗口，见 windowbench 的 broadcast 实测）。</li>
 * </ul>
 *
 * <h2>用法</h2>
 * <pre>
 * java -cp &lt;engine 的 test classpath&gt; \
 *      com.zyd.game.engine.transport.tools.FanOutCostReport [--conns=200] [--frames=300] [--rounds=3] [--out=fanout.tsv] [--engines=1]
 * </pre>
 * 它在本进程内起一个 TCP 引擎、连 {@code --conns} 个客户端（每个都有排空线程，避免 TCP 窗口反压污染计时），
 * 然后对 {@code N = 1, 10, 50, 100, 200}（不超过 {@code --conns}）各测 {@code --frames} 帧。
 *
 * <h2>「按引擎分组」到底占多少（2026-10-26 补的对照档）</h2>
 * {@link TransportManager#sendResponse} 为了"每个引擎只序列化一次"，先对<b>每个引擎 × 每个收件人</b>
 * 做一次会话查表，把名单按属主切开。分档测出来的斜率（0.18~0.19us/人）里，
 * 有多少是分组查表、有多少是真正的写出与入队，<b>只测总量是分不开的</b>。
 * <p>
 * 所以这里加一个<b>预分组对照档</b>：直接把整份名单交给属主引擎的
 * {@code AbstractTransportEngine.sendResponse}，跳过 {@code TransportManager} 那一层。
 * 两个档的差就是分组的成本；再配合 {@code --engines=2}（两个 TCP 端点，收件人全在 0 号引擎上）
 * 可以看出它随引擎数的放大倍数 —— 分组是 {@code O(引擎数 × 收件人数)}，而写出是
 * {@code O(收件人数)}。
 * <p>
 * <b>为什么这个差是"分组"而不是"少了一次写出"</b>：两个档最终都调用<b>同一个</b>
 * {@code AbstractTransportEngine.sendResponse}、传<b>同一份</b>名单、序列化<b>同一条</b>响应；
 * 唯一被跳过的是 {@code TransportManager} 里那层"谁能收到"的筛选。
 * <p>
 * <h2>为什么直写 {@code System.out}</h2>
 * 这是<b>报告出口</b>（仓库约定的例外之一）：结论要能重定向存档、能被 grep。
 */
public final class FanOutCostReport {

    /** 每帧的消息体字节数：取一个接近真实帧（位置 + 少量实体）的量级。 */
    private static final int BODY_BYTES = 64;

    private FanOutCostReport() {
    }

    public static void main(String[] args) throws Throwable {
        int conns = (int) longArg(args, "--conns", 200L);
        int frames = (int) longArg(args, "--frames", 300L);
        int rounds = (int) longArg(args, "--rounds", 3L);
        int engineCount = (int) longArg(args, "--engines", 1L);
        if (engineCount < 1) {
            throw new IllegalArgumentException("--engines 至少是 1，收到 " + engineCount);
        }
        Path out = pathArg(args, "--out=");

        EngineHolder holder = startEngine(engineCount);
        List<Socket> sockets = new ArrayList<>();
        try {
            for (int i = 0; i < conns; i++) {
                sockets.add(openAndDrain(holder.port));
            }
            List<SessionIdentifier> sessions = awaitSessions(holder, conns);

            StringBuilder report = new StringBuilder();
            report.append("扇出成本（TCP / 消息体 ").append(BODY_BYTES).append(" 字节 / 每档 ")
                    .append(frames).append(" 帧 × ").append(rounds).append(" 轮，取各轮最小值）\n");
            report.append("收件人数\t每帧(us)\t每人(us)\n");
            // 先单独量"序列化一次 + 释放"：把固定开销里的序列化部分与逐人写出分开，
            // 否则 1 个收件人那一档的 40~50us 会被误读成"写一个人要 50us"。
            double serializeMicros = measureSerializeOnly(frames);
            // 先把所有档的收件人列表建好：预热要扫完所有档再开始测，
            // 否则"越靠后的档越便宜"—— 第一档承担了 JIT 编译与事件循环预热，
            // 实测 100 人档因此比 200 人档还慢 48%（102.21us vs 68.93us）。
            List<int[]> tiers = new ArrayList<>();
            List<List<SessionIdentifier>> tierRecipients = new ArrayList<>();
            for (int n : new int[]{1, 10, 50, 100, 200}) {
                if (n <= sessions.size()) {
                    tiers.add(new int[]{n});
                    tierRecipients.add(sessions.subList(0, n));
                }
            }
            for (int sweep = 0; sweep < 3; sweep++) {
                for (List<SessionIdentifier> recipients : tierRecipients) {
                    for (int i = 0; i < frames; i++) {
                        holder.transportManager.sendResponse(new ProbeResponse(), recipients);
                    }
                }
            }
            for (int t = 0; t < tiers.size(); t++) {
                int n = tiers.get(t)[0];
                List<SessionIdentifier> recipients = tierRecipients.get(t);
                // 取多轮最小值：这条路径会往 Netty 事件循环里投递任务，单轮很容易被
                // GC 或对端排空线程的抖动污染。
                double perFrameMicros = Double.MAX_VALUE;
                for (int round = 0; round < rounds; round++) {
                    long start = System.nanoTime();
                    for (int i = 0; i < frames; i++) {
                        holder.transportManager.sendResponse(new ProbeResponse(), recipients);
                    }
                    perFrameMicros = Math.min(perFrameMicros, (System.nanoTime() - start) / 1000.0 / frames);
                }
                report.append(n).append('\t')
                        .append(String.format(Locale.ROOT, "%.2f", perFrameMicros)).append('\t')
                        .append(String.format(Locale.ROOT, "%.3f", perFrameMicros / n)).append('\n');
            }
            report.append("\n参考：只序列化一次（getData+release，不含任何写出）= ")
                    .append(String.format(Locale.ROOT, "%.2f", serializeMicros)).append(" us/帧\n");
            report.append(measureGroupingOverhead(holder, tiers, tierRecipients, frames, rounds, engineCount));
            report.append(measureGroupingLoopOnly(holder, tiers, tierRecipients, frames, rounds));
            report.append("读法：每帧 ≈ 固定开销（序列化 + 分组查表 + 首次写出调度） + 人数 × 逐人写出（查表 + 入队）。\n")
                    .append("      「每人(us)」在 1 人档没有意义（等于整个固定开销除以 1）；要看 100/200 档的稳定值。\n")
                    .append("      这是调用方线程的耗时：放进房间 actor 就占该 actor 的时间片，不是网络吞吐上限。\n");
            System.out.print(report);
            if (out != null) {
                Path parent = out.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(out, report.toString(), StandardCharsets.UTF_8);
                System.out.println("已写入 " + out.toAbsolutePath());
            }
        } finally {
            for (Socket socket : sockets) {
                closeQuietly(socket);
            }
            holder.stop();
        }
    }

    /**
     * 「按引擎分组」占多少：同一份名单、同一条响应，一档走
     * {@link TransportManager#sendResponse}（含按属主筛选），一档直接交给属主引擎的
     * {@code AbstractTransportEngine.sendResponse}（跳过筛选）。
     * <p>
     * <b>两档为什么可比</b>：最终都调用同一个 {@code AbstractTransportEngine.sendResponse}，
     * 传同一份名单、序列化同一条响应，调用次数也相同 —— 唯一差别是
     * {@code TransportManager} 对<b>每个引擎 × 每个收件人</b>多做了一次
     * {@code getSessionManager().getSessionImpl(recipient)} 筛选（外加非空时的 ArrayList 与 toArray 分配）。
     * <p>
     * <b>为什么必须两个档都预热</b>：见 {@code main} 里那段"越靠后的档越便宜"的注释 ——
     * 同一档内两个 arm 也会互相承担 JIT 编译，只预热一个 arm 会让另一个 arm 看起来更慢。
     *
     * @return 报告片段（TSV + 读法），不写文件（由调用方统一落盘）
     */
    private static String measureGroupingOverhead(EngineHolder holder,
                                                  List<int[]> tiers,
                                                  List<List<SessionIdentifier>> tierRecipients,
                                                  int frames, int rounds, int engineCount) throws Exception {
        AbstractTransportEngine owning = holder.transportManager.getTransportEngines().get(0);
        StringBuilder sb = new StringBuilder();
        sb.append("\n分组开销对照（--engines=").append(engineCount)
                .append("，收件人全部在 0 号引擎上；分组是 O(引擎数 × 收件人数)，写出是 O(收件人数)）\n");
        sb.append("收件人数\t含分组(us)\t预分组(us)\t差值(us)\t每人差值(us)\n");
        for (int sweep = 0; sweep < 3; sweep++) {
            for (List<SessionIdentifier> recipients : tierRecipients) {
                SessionIdentifier[] array = recipients.toArray(new SessionIdentifier[0]);
                for (int i = 0; i < frames; i++) {
                    holder.transportManager.sendResponse(new ProbeResponse(), recipients);
                    owning.sendResponse(new ProbeResponse(), array);
                }
            }
        }
        for (int t = 0; t < tiers.size(); t++) {
            int n = tiers.get(t)[0];
            List<SessionIdentifier> recipients = tierRecipients.get(t);
            SessionIdentifier[] array = recipients.toArray(new SessionIdentifier[0]);
            double grouped = Double.MAX_VALUE;
            double preGrouped = Double.MAX_VALUE;
            // 两个 arm 在同一轮里各跑一遍、各自取最小值：避免"先测的那个独占冷启动"。
            for (int round = 0; round < rounds; round++) {
                long start = System.nanoTime();
                for (int i = 0; i < frames; i++) {
                    holder.transportManager.sendResponse(new ProbeResponse(), recipients);
                }
                grouped = Math.min(grouped, (System.nanoTime() - start) / 1000.0 / frames);
                start = System.nanoTime();
                for (int i = 0; i < frames; i++) {
                    owning.sendResponse(new ProbeResponse(), array);
                }
                preGrouped = Math.min(preGrouped, (System.nanoTime() - start) / 1000.0 / frames);
            }
            double delta = grouped - preGrouped;
            sb.append(n).append('\t')
                    .append(String.format(Locale.ROOT, "%.2f", grouped)).append('\t')
                    .append(String.format(Locale.ROOT, "%.2f", preGrouped)).append('\t')
                    .append(String.format(Locale.ROOT, "%.2f", delta)).append('\t')
                    .append(String.format(Locale.ROOT, "%.3f", delta / n)).append('\n');
        }
        return sb.toString();
    }

    /**
     * <b>只量分组那层循环</b>（不含序列化、不含任何写出、不碰 socket）：把
     * {@link TransportManager#sendResponse} 里"每个引擎 × 每个收件人查一次会话"那段原样跑一遍。
     * <p>
     * <b>为什么还要这一档</b>：{@link #measureGroupingOverhead} 是端到端差值，200 人档会混进
     * TCP 反压与 GC（2026-10-26 第一次跑就出现 200 人档差值 11.56us <b>小于</b> 100 人档 21.27us
     * 这种不可能的非单调）。这一档没有网络、没有序列化，只有查表与分配，所以数字稳，
     * 可以直接当"分组每人多少"的判据；端到端那一档只用来验证"量级对得上"。
     * <p>
     * 用反射拿 {@code getSessionManager()}：它是 {@code protected}，本工具在测试树里、与引擎同模块。
     *
     * @return 报告片段（TSV），不写文件
     */
    private static String measureGroupingLoopOnly(EngineHolder holder,
                                                  List<int[]> tiers,
                                                  List<List<SessionIdentifier>> tierRecipients,
                                                  int frames, int rounds) throws Exception {
        List<AbstractTransportEngine> engines = holder.transportManager.getTransportEngines();
        Method getSessionManager = AbstractTransportEngine.class.getDeclaredMethod("getSessionManager");
        getSessionManager.setAccessible(true);
        // 只在这一步用反射（拿 ISessionManager 实例）；查表本身是接口调用，
        // 与生产代码同形（TransportManager 里也是 engine.getSessionManager().getSessionImpl(id)）。
        // 若这里改成 Method.invoke，每次多 10~20ns，会把"分组每人多少"抬高一个数量级。
        List<ISessionManager> managers = new ArrayList<>(engines.size());
        for (AbstractTransportEngine engine : engines) {
            managers.add((ISessionManager) getSessionManager.invoke(engine));
        }
        StringBuilder sb = new StringBuilder();
        sb.append("\n分组循环单独计时（无序列化、无写出、无 socket；引擎数=").append(engines.size())
                .append("，收件人全在 0 号引擎上）\n");
        sb.append("收件人数\t分组(us)\t每人(ns)\t命中数\t只查表(us)\t只查表每人(ns)\n");
        for (int sweep = 0; sweep < 5; sweep++) {
            for (List<SessionIdentifier> recipients : tierRecipients) {
                for (int i = 0; i < frames; i++) {
                    groupOnce(managers, recipients);
                    countHits(managers, recipients);
                }
            }
        }
        for (int t = 0; t < tiers.size(); t++) {
            int n = tiers.get(t)[0];
            List<SessionIdentifier> recipients = tierRecipients.get(t);
            double best = Double.MAX_VALUE;
            int owned = 0;
            for (int round = 0; round < rounds; round++) {
                long start = System.nanoTime();
                for (int i = 0; i < frames; i++) {
                    owned = groupOnce(managers, recipients);
                }
                best = Math.min(best, (System.nanoTime() - start) / 1000.0 / frames);
            }
            double lookupsOnly = Double.MAX_VALUE;
            for (int round = 0; round < rounds; round++) {
                long start = System.nanoTime();
                for (int i = 0; i < frames; i++) {
                    countHits(managers, recipients);
                }
                lookupsOnly = Math.min(lookupsOnly, (System.nanoTime() - start) / 1000.0 / frames);
            }
            sb.append(n).append('\t')
                    .append(String.format(Locale.ROOT, "%.3f", best)).append('\t')
                    .append(String.format(Locale.ROOT, "%.1f", best * 1000.0 / (n * managers.size())))
                    .append('\t').append(owned).append('\t')
                    .append(String.format(Locale.ROOT, "%.3f", lookupsOnly)).append('\t')
                    .append(String.format(Locale.ROOT, "%.1f", lookupsOnly * 1000.0 / (n * managers.size())))
                    .append('\n');
        }
        sb.append("读法：「每人(ns)」已按 引擎数 × 收件人数 摊（分组就是这个量级 × 引擎数）。\n")
                .append("      「命中数」应等于收件人数：不等说明有收件人不在任何引擎里，那一档不可比。\n")
                .append("      「只查表」= 同样的查表但<b>不建命中名单</b>；两者之差就是建名单（分配 + 逐人 add）的成本。\n");
        return sb.toString();
    }

    /** 与 {@link #groupOnce} 同形的查表，但<b>不</b>建命中名单：用来把"查表"与"建名单"拆开。 */
    private static int countHits(List<ISessionManager> managers, List<SessionIdentifier> recipients) {
        int hits = 0;
        for (ISessionManager manager : managers) {
            for (SessionIdentifier recipient : recipients) {
                if (recipient != null && manager.getSessionImpl(recipient) != null) {
                    hits++;
                }
            }
        }
        return hits;
    }

    /**
     * 原样复刻 {@link TransportManager#sendResponse} 的分组循环，返回最后一遍命中的收件人数。
     * <p>
     * 与生产代码的唯一差别是：这里<b>不</b>把结果交给引擎写出（那部分由另外两档量）。
     */
    private static int groupOnce(List<ISessionManager> managers, List<SessionIdentifier> recipients) {
        int lastOwned = 0;
        for (ISessionManager manager : managers) {
            List<SessionIdentifier> owned = null;
            for (SessionIdentifier recipient : recipients) {
                if (recipient != null && manager.getSessionImpl(recipient) != null) {
                    if (owned == null) {
                        owned = new ArrayList<>(recipients.size());
                    }
                    owned.add(recipient);
                }
            }
            if (owned != null) {
                lastOwned = owned.size();
            }
        }
        return lastOwned;
    }

    /**
     * 只量"序列化一次 + 释放"，不含任何写出：用来把固定开销里的序列化部分单独拎出来。
     * <p>
     * 判据：若这个数远小于 1 个收件人档的每帧耗时，那说明固定开销的大头在<b>写出路径</b>
     * （会话查表 + channel 入队），而不是序列化 —— 这决定了"要不要优化序列化"。
     */
    private static double measureSerializeOnly(int frames) {
        // 预热要足够多：第一次跑只给 100 次预热时测出 29.40us/帧 —— 那是解释执行
        // （每轮 64 次 writeByte 走接口分派 + 池化分配），不是序列化成本。
        for (int i = 0; i < 20_000; i++) {
            new ProbeResponse().getData(1).release();
        }
        double best = Double.MAX_VALUE;
        for (int round = 0; round < 3; round++) {
            long start = System.nanoTime();
            for (int i = 0; i < frames; i++) {
                new ProbeResponse().getData(1).release();
            }
            best = Math.min(best, (System.nanoTime() - start) / 1000.0 / frames);
        }
        return best;
    }

    /**
     * 连一个客户端并起一个排空线程。
     * <p>
     * <b>为什么必须排空</b>：不读的话接收窗口很快填满，Netty 的写会转入排队（{@code isWritable=false}），
     * 于是"扇出耗时"里混进了反压 —— 那测的就不是逐人写出成本了。
     */
    private static Socket openAndDrain(int port) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
        socket.setTcpNoDelay(true);
        Thread drain = new Thread(() -> {
            byte[] buffer = new byte[8192];
            try (InputStream in = socket.getInputStream()) {
                while (in.read(buffer) >= 0) {
                    // 丢弃：本工具只关心服务端"写出去"的耗时，不校验内容。
                }
            } catch (IOException ignored) {
                // 连接被关闭是正常收尾。
            }
        }, "fanout-drain");
        drain.setDaemon(true);
        drain.start();
        return socket;
    }

    /**
     * 等引擎把 N 条连接都登记成会话，然后取出它们的 {@link SessionIdentifier}。
     * <p>
     * <b>为什么用反射</b>：引擎没有公开"列出全部会话"的 API（也不该为诊断工具加一个）——
     * 会话表的持有者是 {@code SessionManager.registeredSessionMap}，而 {@code getSessionManager()}
     * 是 {@code protected}。本工具在测试树里、与引擎同模块，{@code setAccessible} 是允许的；
     * 生产代码不碰这条路径。
     */
    private static List<SessionIdentifier> awaitSessions(EngineHolder holder, int expected) throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (holder.transportManager.getRegisteredSessionCount() >= expected) {
                List<SessionIdentifier> sessions = sessionIdentifiers(holder);
                if (sessions.size() >= expected) {
                    return sessions;
                }
            }
            Thread.sleep(20);
        }
        throw new IllegalStateException("10 秒内只建出 "
                + holder.transportManager.getRegisteredSessionCount() + "/" + expected + " 个会话");
    }

    @SuppressWarnings("unchecked")
    private static List<SessionIdentifier> sessionIdentifiers(EngineHolder holder) throws Exception {
        AbstractTransportEngine engine = holder.transportManager.getTransportEngines().get(0);
        Method getSessionManager = AbstractTransportEngine.class.getDeclaredMethod("getSessionManager");
        getSessionManager.setAccessible(true);
        Object sessionManager = getSessionManager.invoke(engine);
        Field mapField = SessionManager.class.getDeclaredField("registeredSessionMap");
        mapField.setAccessible(true);
        Map<Integer, SessionImpl> map = (Map<Integer, SessionImpl>) mapField.get(sessionManager);
        return new ArrayList<>(map.values());
    }

    private static EngineHolder startEngine(int engineCount) throws Throwable {
        String originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        String originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        String originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        String originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        Path baseDir = Files.createTempDirectory("engine-fanout-base");
        Path workspaceDir = Files.createTempDirectory("engine-fanout-workspace");
        Path protoDir = Files.createTempDirectory("engine-fanout-proto");
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                "tcpInByteNumLimit: 4096",
                // 默认 tcpMaxConnLimitPerIP=10：本工具所有连接都来自 127.0.0.1，必须抬高，
                // 否则只会建出 10 个会话（第一次跑就踩到：报「10 秒内只建出 10/200 个会话」）。
                "tcpMaxConnLimitPerIP: 1000",
                ""), StandardCharsets.UTF_8);
        StringBuilder endpoints = new StringBuilder("transportEngines:\n");
        for (int i = 0; i < engineCount; i++) {
            endpoints.append("  - className: \"").append(TCPNettyEngine.class.getName()).append("\"\n")
                    .append("    port: 0\n");
        }
        Files.writeString(baseDir.resolve("transport.yaml"), endpoints.toString(), StandardCharsets.UTF_8);

        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

        EngineHolder holder = new EngineHolder();
        holder.originalProperties = new String[]{originalConfigPath, originalWorkspacePath,
                originalProtoDescPath, originalProtoMappingPath};
        holder.engine = new GameServerEngine();
        holder.engine.getConfig().execute();
        holder.engine.getMessageHandlerFactory().execute();
        holder.transportManager = holder.engine.getTransportManager();
        holder.transportManager.execute();
        holder.port = holder.transportManager.getTransportEngines().get(0).getBoundPort();
        return holder;
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // 收尾路径，忽略。
        }
    }

    private static long longArg(String[] args, String prefix, long defaultValue) {
        for (String arg : args) {
            if (arg.startsWith(prefix + "=")) {
                return Long.parseLong(arg.substring(prefix.length() + 1));
            }
        }
        return defaultValue;
    }

    private static Path pathArg(String[] args, String prefix) {
        for (String arg : args) {
            if (arg.startsWith(prefix)) {
                return Path.of(arg.substring(prefix.length()));
            }
        }
        return null;
    }

    /** 引擎 + 它的属性现场；{@link #stop()} 负责回滚并把系统属性还原。 */
    private static final class EngineHolder {

        private GameServerEngine engine;
        private TransportManager transportManager;
        private int port;
        private String[] originalProperties;

        void stop() {
            try {
                if (transportManager != null) {
                    transportManager.rollback();
                }
                if (engine != null && engine.getMessageHandlerFactory() != null) {
                    engine.getMessageHandlerFactory().rollback();
                }
            } finally {
                String[] keys = {SystemPropertyKeys.CONFIG_PATH, SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                        SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, SystemPropertyKeys.PROTO_MAPPING_PATH};
                for (int i = 0; i < keys.length; i++) {
                    if (originalProperties[i] == null) {
                        System.clearProperty(keys[i]);
                    } else {
                        System.setProperty(keys[i], originalProperties[i]);
                    }
                }
            }
        }
    }

    /** 探针响应：固定长度的消息体，用来让"序列化 + 逐人写出"的耗时可比。 */
    private static final class ProbeResponse extends Response {

        @Override
        public byte getMessageType() {
            return 0x7F;
        }

        @Override
        protected int estimateDataLength() {
            return BODY_BYTES;
        }

        @Override
        protected void writeTo(ByteBuf output) {
            for (int i = 0; i < BODY_BYTES; i++) {
                output.writeByte(i);
            }
        }
    }
}
