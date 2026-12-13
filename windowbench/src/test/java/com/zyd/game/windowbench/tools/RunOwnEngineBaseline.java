package com.zyd.game.windowbench.tools;

import com.zyd.game.actor.ActorRuntimeMonitor;
import com.zyd.game.actor.ActorRuntimeStats;
import com.zyd.game.actor.TypePermitStats;
import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.metrics.EngineMetrics;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.session.SessionRequestLane;
import com.zyd.game.engine.transport.compression.CompressionConfig;
import com.zyd.game.engine.transport.kcp.KcpAead;
import com.zyd.game.engine.transport.kcp.KcpClock;
import com.zyd.game.engine.transport.kcp.KcpConfig;
import com.zyd.game.engine.transport.kcp.KcpConnection;
import com.zyd.game.engine.transport.kcp.KcpNettyEngine;
import com.zyd.game.engine.transport.kcp.KcpParameters;
import com.zyd.game.engine.transport.kcp.KcpSessionKeys;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;
import com.zyd.game.engine.transport.udp.UdpNettyEngine;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.windowbench.Report;
import com.zyd.game.windowbench.RunRecorder;
import com.zyd.game.windowbench.client.MessageCodec;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.fleet.LatencyHistogram;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 对着<b>自有引擎</b>（{@code com.zyd.game:engine}）跑一轮端到端基准并落盘留底。
 *
 * <h2>两种链路（{@code --transport}，2026-10-15 加）</h2>
 * <ul>
 * <li>{@code --transport=tcp}（默认）：裸 TCP 长连接，与 2026-10-12 起的历史留底同口径；</li>
 * <li>{@code --transport=udp}：裸 UDP（一条连接一个本地端口、一个数据报一条完整帧）。
 *     引擎侧必须真的起 {@code UdpNettyEngine} 端点 —— 本工具会按这个开关写
 *     {@code transport.yaml}（见 {@code writeEngineConfig}），所以 {@code --engine=in-process}
 *     时不需要手工配。
 *     <p>
 *     <b>UDP 模式有两条通道（2026-10-16，D7）</b>：引擎侧"未认领的 UDP 会话什么都不通"
 *     （连心跳都被整包丢弃），而认领凭证必须由<b>可靠通道</b>上的业务登录签发 ——
 *     所以配置里多一个 TCP 端点（{@code --claim-port}，进程内由本工具挑），
 *     每条连接先经它做一次"测试登录"拿凭证、再在 UDP 上认领，然后才开始压。
 *     认领是一次性的，对稳态吞吐没有可测影响；它的价值是<b>证明这条路在生产配置下真的能跑通</b>。
 *     顺带的好处：基准开始模拟真实客户端的"两条通道同时存在"（用户 2026-10-15 明确的架构）。</li>
 * </ul>
 * <b>两种链路的数字不可直接混比</b>：内核替 TCP 重传，UDP 不重传 —— 于是 TCP 上丢包表现为
 * 延迟尖刺，UDP 上丢包就是一次永久失败（本工具对 UDP 的口径是"超时记一次失败后继续压"，
 * 所以 UDP 的 {@code errors} 是<b>丢包计数</b>，而 TCP 的 {@code errors} 是<b>故障计数</b>）。
 * 要比就比<b>吞吐</b>与 <b>RTT</b>，且必须同一台机器、同一档位、同一窗口长度各跑一轮。
 *
 * <h2>两种负载（{@code --mode}）</h2>
 * 两种模式跑的是<b>同一条</b>传输链路（{@code 连接 → Netty 读取 → 帧切分（粘包/断包）→
 * 会话表 → 处理器分发 → 响应写出}），差别只在"处理器那一层"：
 * <ul>
 * <li>{@code --mode=pingpong}（默认）：{@code PING_PONG(3)} + JSON 载荷。心跳处理器<b>有意不过</b>
 *     {@code SessionRequestLane}（见该处理器 javadoc），所以这条路径里没有 actor 泳道的
 *     入队与串行化成本，是"传输层能跑多少"的上界；</li>
 * <li>{@code --mode=lane}：{@code ADMIN(1)} + 手写二进制载荷，走的是
 *     {@code MessageAsynHandler} → {@code SessionRequestLane.submit} →
 *     会话 actor 邮箱。它测的是"每条请求都要过一次泳道"的代价，也就是业务消息的形状。</li>
 * </ul>
 * 两种模式都<b>零外部产物</b>：不需要 protobuf 描述符、不需要业务扩展、不需要数据库，
 * 因此任何机器上都能复现同一份负载。
 *
 * <p>
 * <b>{@code --mode=lane} 的负载是什么</b>：一条真 protobuf 的 CmdPb 请求（自建测试样例
 * {@link OwnEngineLaneProtocol}，cmd {@code B_1}），由基准自带的
 * {@link OwnEngineLaneExtension} 回一条 {@code value + 1} 的响应。选它而不是"随便找条现有消息"的理由：
 * <ul>
 * <li>它覆盖的是<b>业务消息的形状</b>：进泳道 → 反序列化 → 扩展分发 → 业务方法 → 序列化 → 回包，
 *     一步都不少；</li>
 * <li>响应值是"请求值 + 1"，所以压测端能断言"这条响应确实是引擎针对<b>这一条</b>请求生成的"，
 *     而不是收到了别的字节；断言失败计入 {@code errors} 并在留底里给出首例原因；</li>
 * <li>测试样例是自建的（不读 {@code 上游工程} 的生成产物），所以本基准在任何机器上都能复现。</li>
 * </ul>
 * <b>为什么不用 admin 通道当泳道负载</b>（2026-10-12 实测后放弃）：admin 处理器确实走泳道，
 * 但它的拒绝分支会顺手 {@code closeSessionAsyn(ILLEGAL_ADMIN)} —— 实测每连接约 10 条请求就被断连
 * （压测端看到 {@code EOFException}），量出来的是"连接建立 + 一条请求"，不是泳道吞吐。
 *
 * <p>
 * <b>刻意不测</b>（读数字前必须知道，否则会把它当"整机承载量"）：
 * <ul>
 * <li><b>业务逻辑与下游</b>：没有 DB/Redis/RMI，业务方法只做一次 {@code value+1}（lane 模式测到的是
 *     "进泳道 → 反序列化 → 分发 → 回包"的固定开销，不是某条业务消息的处理时长）；</li>
 * <li><b>真实业务的 schema</b>：泳道模式的 protobuf 是自建测试样例（两个字段），不是线上消息
 *     —— 字段越多、嵌套越深，序列化开销越大；</li>
 * <li><b>WebSocket 载体</b>：本工具只有裸 TCP 与裸 UDP 两条链路（{@code --transport}）。
 *     引擎侧的 WebSocket 端点（{@code WebSocketNettyEngine}）不在本基准里 ——
 *     它的组帧开销要用压测工具的舰队模式（{@code transport="websocket"}）去量。</li>
 * </ul>
 * 因此本基准回答的是"引擎的<b>连接 + 单条消息处理</b>这一层能跑多少"，不是"整服能承载多少玩家"。
 *
 * <h2>两种被测端位置（{@code --engine}）</h2>
 * <ul>
 * <li>{@code --engine=in-process}（默认）：本工具在<b>自己的 JVM 里</b>启动引擎
 *     （{@code new GameServerEngine(); engine.start()}），负责挑端口、写引擎配置、生成测试样例，
 *     并能读引擎内部计数（会话数、actor 额度/背压）。<b>代价</b>：压测线程与被测线程抢同一批 CPU、
 *     共享同一个堆，所以高连接档下"客户端饱和"与"服务端饱和"<b>分不开</b>；</li>
 * <li>{@code --engine=external --host=&lt;地址&gt; --port=&lt;端口&gt;}：引擎<b>已经在别处</b>跑着
 *     （另一个进程、可能另一台机器）。本工具不启动也不关闭它，只连 {@code host:port}。
 *     引擎侧入口见 {@code engine-demo} 的 {@code RunEngine}；配置模板仍然随本次结果写到
 *     {@code engine-config/}（否则"当时引擎按什么配置跑的"就无从核对），
 *     但<b>不</b>在本进程里应用它。
 *     <b>拿不到的东西</b>：会话数/关闭数记 {@code -1}、actor 读数标"不可得" ——
 *     "没采集"与"没发生"在数字上都是 0，所以宁可标成不可得（见 {@code MetricGlossary} 的口径）。</li>
 * </ul>
 * 两种位置下"压测端这一侧"完全一样（同样的连接、同样的帧、同样的断言），所以数字可以直接对比 ——
 * 差别只在"被测端是否与压测端共享 CPU"。这也是把 {@code --engine} 做成显式开关的原因：
 * 让"哪些前提变了"写进报告，而不是藏在"这次有没有给 --port"里。
 *
 * <h2>落盘</h2>
 * 结果落在 {@code game-platform/windowbench/results/<时间戳>-own-engine-<mode>-<transport>/}：
 * {@code meta.txt}（元信息）/ {@code report.txt}（完整控制台）/ {@code report.html}（自包含报告，
 * 列注解取自 {@code MetricGlossary}）/ {@code windows.tsv}（每个连接档位一行，机器可读，
 * 含 {@code transport} 列）/ {@code steps.tsv} / {@code conclusion.txt}（结论 + 适用前提），
 * 另有跨运行汇总 {@code platform-results/windows-history.tsv}。引擎的运行期配置写在 {@code engine-config/} 里，
 * 与结果同目录 —— 这样"当时用的是哪份配置"不用猜。
 *
 * <h2>用法</h2>
 * <pre>
 * java -cp &lt;classpath&gt; com.zyd.game.windowbench.tools.RunOwnEngineBaseline --mode=lane --sweep=8,32,128 --duration=10
 * java -cp &lt;classpath&gt; com.zyd.game.windowbench.tools.RunOwnEngineBaseline --transport=udp --mode=pingpong --conns=32 --duration=10 --repeat=3
 * java -cp &lt;classpath&gt; com.zyd.game.windowbench.tools.RunOwnEngineBaseline --engine=external --host=10.0.0.5 --port=61234 --conns=32
 * </pre>
 * 参数（都可缺省）：{@code --mode=pingpong|lane}（负载模式，见上）/
 * {@code --transport=tcp|udp}（链路，见上；UDP 时本工具会写一份含【TCP 可靠通道 + UDP 被测端点】
 * 的 {@code transport.yaml}）/
 * {@code --claim-port=<tcpPort>}（<b>只对 {@code --transport=udp|kcp}</b> 有意义：可靠通道的 TCP 端口；
 * 进程内模式可省略（本工具挑一个空闲端口），{@code --engine=external} 时必须给）/
 * {@code --claim-timeout-ms=<n>}（<b>只对 {@code --transport=udp|kcp}</b> 有意义：写进引擎配置的
 * {@code claimTimeoutMS}，即认领凭证有效期 = 未认领会话的回收超时；不给 = 引擎默认 5000）/
 * {@code --engine=in-process|external} + {@code --host} + {@code --port}（被测端位置，见上）/
 * {@code --sweep=8,32,128}（连接档位）/ {@code --conns=32}（不扫描时只跑一档）/
 * {@code --duration=10}（每档每次测量秒数）/ {@code --warmup=2}（每档预热秒数）/
 * {@code --repeat=1}（每档重复几次，做基线建议 ≥3：重复之间的极差就是这台机器能分辨的最小差异）/
 * {@code --payload=64}（载荷字节数；两种模式都生效，lane 模式用填充参数凑长度）/
 * {@code --inByteNumLimit=65536}（引擎的上行帧长上限；<b>UDP 的接收缓冲 = 4 + 它</b> ——
 * 调小能让"每个数据报的读都分配 64KB"变成"分配 1KB 多"，实测对吞吐没有可测影响，
 * 见模块文档 §十一·二第 3 条）/
 * {@code --loss=<百分比>}（<b>只对 {@code --transport=udp} 有意义</b>：起一个丢包代理，
 * 把"真实网络会丢包"搬进回环实验；<b>出现即起代理</b>，所以 {@code --loss=0} 是"代理开销"的对照组。
 * 见 {@link UdpLossProxy}）/
 * {@code --semantics=state|frame}（<b>只对 {@code --mode=broadcast} 有意义</b>：
 * {@code state} = 状态同步（最新优先、不补帧，默认）/ {@code frame} = 帧同步（可靠有序、
 * 缺帧发 NACK 从服务端环形缓冲补发））/
 * {@code --frame-rate=20}（<b>只对 {@code --mode=broadcast} 有意义</b>：服务端推帧的帧率 Hz，
 * 由客户端在订阅请求里声明、服务端回显实际生效值）/
 * {@code --kcp-aead-key=<64个hex字符>} + {@code --kcp-aead-key-id=<正整数>}（<b>只对
 * {@code --transport=kcp} 有意义</b>：给 KCP 数据报加 AES-256-GCM；不给 = 明文。给了就必须生效）/
 * {@code --kcp-aead-per-session=true}（<b>只对 {@code --transport=kcp} 且给了 key</b> 有意义：
 * 每个会话用自己那把钥匙 —— 由（PSK, 登录凭证）经 HKDF-SHA256 派生，引擎侧要同时配
 * {@code kcp.aead.perSessionKeys: true}）/
 * {@code --kcp-mtu} / {@code --kcp-interval} / {@code --kcp-fast-resend} / {@code --kcp-nodelay}
 * （<b>只对 {@code --transport=kcp}</b> 有意义：KCP 参数曲线的自变量。不写 = 引擎默认值；
 * 给了就【同时】写进引擎配置与客户端连接，两处同源 —— 尤其 mtu 同时是引擎的接收缓冲上限）/
 * {@code --in-flight=<n>}（<b>只对 {@code --transport=tcp|kcp}</b> 有意义：每条连接同时保持几条
 * 请求在途，默认 1 = 串行。>1 时吞吐不再被 1/RTT 钉住，p99 里含排队时间 ——
 * 与 {@code =1} 的数字不可直接比吞吐）/
 * {@code --kcp-endpoints=<n>}（<b>只对 {@code --transport=kcp}</b> 有意义：写 n 个 KCP 端点，
 * 客户端按 {@code connIndex % n} 分散。每个端点 = 一条 DatagramChannel = 一个独立 EventLoop 线程，
 * 所以这是"单端点上限 ≈ 一个线程"的唯一配置级解法。暂不支持与 {@code --loss} 同时用）/
 * {@code --compress-min-bytes=<n>}（<b>上行帧压缩（S2）</b>：内层体 ≥ n 且压完更小才发 103 压缩帧；
 * <b>默认 0 = 关闭</b>，关闭时线上字节与改造前逐字节一致 —— 这是与历史留底可比的基线口径。
 * 打开后客户端会发 103，服务端对该会话的响应也会跟着压缩（响应跟随请求）。广播模式不适用：
 * 服务端推帧是多收件人、按设计永不压缩）/
 * {@code --server-compression=true}（<b>服务端出站压缩（S3）</b>：写进端点级
 * {@code transportEngines[].compression}，默认 false。它<b>只压「客户端发过 103」的会话</b>，
 * 所以客户端压缩关闭时它不改变任何字节 —— 这正是灰度第一步（服务端先上线）要验的事。
 * TCP 模式下它会额外写出一个显式 TCP 端点（压缩是端点级配置）；广播模式不适用）/
 * {@code --server-compression-level} / {@code --server-compression-min-bytes} /
 * {@code --server-compression-max-bytes}（服务端压缩的三个参数；<b>只在
 * {@code --server-compression=true} 时生效</b>，给了却没开开关会直接报错）/
 * {@code --timeout=3000}（单次往返超时毫秒）。
 *
 * <h2>并发约定</h2>
 * 每个连接一个线程，各自持有自己的 {@link LatencyHistogram}（结束时 merge，避免热字段竞争）；
 * 计数器用 {@link AtomicLong}。{@code in-process} 模式下引擎在本进程内启动，跑完 {@code shutdown()}
 * 并等待终止；{@code external} 模式下本工具不碰引擎生命周期。
 */
public final class RunOwnEngineBaseline {

    /**
     * 每个连接档位一行的表头；列名与 {@code MetricGlossary} 里的规范名对齐。
     * <p>
     * {@code mode} 与 {@code transport} 放在 {@code conns} 之后：跨运行汇总表里不同模式、
     * 不同链路的行会混在一起，这两列是"这行数字是哪条链路"的唯一凭据
     * （同名指标在两种模式、两种链路上的含义都不同）。
     */
    private static final String WINDOW_HEADER = String.join("\t",
            "conns", "mode", "transport", "repeat", "roundTrips", "throughput", "rttP50us", "rttP90us",
            "rttP99us", "rttMaxUs", "errors", "engineSessions", "engineClosedSessions", "laneRejected",
            "laneDenied", "note");

    /**
     * 广播模式每个窗口一行的表头（<b>独立一份，不并进 {@code windows.tsv}</b>）。
     * <p>
     * <b>为什么不并</b>：{@code windows.tsv} 的语义是"往返/秒 + RTT + errors"，
     * 而广播是"帧/秒 + 帧延迟 + 丢帧数"—— 同一个列名在两种负载下是两件事，
     * 混在一张表里只会让人拿"帧/秒"去和"往返/秒"比。仓库里已经为"两种负载混在一张表却
     * 看不出来源"付过一次代价（{@code mode} 列就是这么来的），这里直接分表。
     */
    private static final String BROADCAST_HEADER = String.join("\t",
            "conns", "mode", "semantics", "transport", "repeat", "frameRateHz", "frames",
            "framesPerSec", "lostFrames", "lostPercent", "nacks", "recovered",
            "frameP50us", "frameP90us", "frameP99us", "frameMaxUs", "stalls", "note");

    /** 广播模式的默认帧率（Hz）。取值判据：状态同步的常见档位是 10~30Hz，20 落在中间。 */
    private static final int DEFAULT_FRAME_RATE_HZ = 20;

    /**
     * 帧率上限（Hz）。超过它时"服务端的定时器精度"与"一次 tick 的耗时"会成为瓶颈，
     * 于是数字讲的是 {@code ScheduledExecutorService} 的调度精度，而不是引擎的写出能力。
     */
    private static final int MAX_FRAME_RATE_HZ = 1000;

    /**
     * 负载模式：决定"客户端发什么帧、断言什么响应、引擎侧要写哪份配置"。
     * <p>
     * 三个行为（载荷、帧类型、响应断言）必须成套切换，所以放在同一个枚举里而不是三个 boolean 参数 ——
     * 参数化会让"发了心跳却按 admin 断言"这种组合能编译通过，而那正是最难查的一类错误
     * （现象是 errors 全 0 或全满，却看不出是模式没对上）。
     */
    private enum LoadMode {
        /** 心跳路径：{@code PING_PONG(3)} + JSON，处理器同步处理，<b>不过</b> actor 泳道。 */
        PINGPONG("pingpong", "心跳（PING_PONG/JSON，不过泳道）"),
        /**
         * 泳道路径：{@code CmdPbWithoutSeq(2)} + 真 protobuf 载荷，处理器是
         * {@code MessageAsynHandler}，<b>过</b> actor 泳道，由 {@link OwnEngineLaneExtension} 回包。
         */
        LANE("lane", "CmdPb 扩展往返（protobuf 载荷，过 actor 泳道）"),
        /**
         * 广播：服务端按固定帧率推帧，客户端<b>不等响应</b>（2026-10-19 加）。
         * <p>
         * <b>为什么它不能复用 {@link #drive}</b>：那个循环是"发一条 → 等一条"，
         * 而广播是"只收"。5% 丢包下串行往返崩塌 332 倍（§十一·三）就是串行模型的失真 ——
         * 用那个模型评估 UDP 端点容量会得出完全错误的结论。
         * <p>
         * 语义（最新优先 / 可靠有序）由 {@code --semantics} 决定，见
         * {@link OwnEngineBroadcastProtocol.Semantics}。
         */
        BROADCAST("broadcast", "服务端按帧率广播（不等响应）");

        final String id;
        final String description;

        LoadMode(String id, String description) {
            this.id = id;
            this.description = description;
        }

        static LoadMode of(String raw) {
            for (LoadMode mode : values()) {
                if (mode.id.equals(raw)) {
                    return mode;
                }
            }
            throw new IllegalArgumentException("--mode 只支持 pingpong、lane 或 broadcast，收到：" + raw);
        }

        /** 结果目录前缀：模式与链路都进目录名（否则汇总表与目录里都分不清是哪条链路）。 */
        String runCommand(TransportKind transport) {
            return runCommand(transport.id);
        }

        String runCommand(String transportId) {
            return "own-engine-" + id + "-" + transportId;
        }

        /**
         * 造一条请求载荷。
         *
         * @param payloadBytes 目标载荷字节数；两种模式都生效（心跳补空格、泳道填 {@code filler} 字段），
         *                     因为包体大小本身影响吞吐，不该只让一种模式可调
         * @param connIndex    连接序号（0 起）；泳道模式用它给 {@code value} 一个不同的初值，
         *                     这样"响应是针对这一条请求生成的"才断言得出来
         */
        byte[] payload(int payloadBytes, int connIndex) {
            return switch (this) {
                case PINGPONG -> pingPayload(payloadBytes);
                case LANE -> lanePayload(payloadBytes, connIndex);
                // 广播模式不发请求：载荷由服务端按订阅参数填充（见 OwnEngineBroadcastProtocol.filler）。
                case BROADCAST -> throw new IllegalStateException(
                        "broadcast 模式不走 drive()：它只收不发（见 driveBroadcast）");
            };
        }

        /**
         * 把载荷编成<b>一整帧</b>（长度前缀 + 类型 + [cmd] + 载荷）。
         * <p>
         * 两种模式的帧布局不同，而且差别<b>不在长度前缀</b>上：心跳的载荷直接跟在类型字节后面，
         * CmdPb 的载荷前面还有 {@code [cmdLen][cmd]}。所以泳道模式交给
         * {@link MessageCodec#encode}（它实现了这条契约），心跳模式手写（它没有 cmd 字段）。
         * <p>
         * <b>为什么返回整帧、而不是直接写出去</b>（2026-10-15 加 UDP 时改）：
         * TCP 把整帧写进流、UDP 把整帧装进一个数据报 —— 两种链路共用同一份编码，
         * 才谈得上"两种链路的数字可比"（这也是 {@link Link} 这一层的意义）。
         */
        byte[] encodeFrame(byte[] payload) {
            if (this == LANE) {
                return MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ,
                        OwnEngineLaneProtocol.CMD, payload);
            }
            if (this == BROADCAST) {
                throw new IllegalStateException(
                        "broadcast 模式不走 drive()：它只收不发（见 driveBroadcast）");
            }
            byte[] frame = new byte[4 + 1 + payload.length];
            writeInt(frame, 0, 1 + payload.length);
            frame[4] = PINGPONG_MESSAGE_TYPE;
            System.arraycopy(payload, 0, frame, 5, payload.length);
            return frame;
        }

        /**
         * 本模式期望的响应类型字节。
         * <p>
         * 单独一个方法而不是复用 {@link #writeFrame} 里的判断：读侧要能独立回答"我该期待什么"，
         * 否则将来加一种"请求/响应类型不同"的消息时，读侧会静默沿用请求类型。
         */
        byte responseType() {
            if (this == BROADCAST) {
                return MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ;
            }
            return this == PINGPONG ? PINGPONG_MESSAGE_TYPE : MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ;
        }

        /**
         * 响应不符合预期时的原因；符合预期返回 {@code null}。
         * <p>
         * 返回值而不是只给 boolean：失败时最需要知道的就是"差在哪"，
         * 只记一个 {@code errors++} 会让"服务端没回"与"回错了东西"变成同一个数字。
         *
         * @param requestPayload 本线程发出的载荷（泳道模式用它算期望的回显值）
         * @param responseBody   响应帧里类型字节之后的部分（泳道模式还含 {@code [cmdLen][cmd]}）
         */
        String failureReason(byte[] requestPayload, byte[] responseBody) {
            if (this == BROADCAST) {
                throw new IllegalStateException(
                        "broadcast 模式不走 drive()：它只收不发（见 driveBroadcast）");
            }
            if (this == PINGPONG) {
                String body = new String(responseBody, StandardCharsets.UTF_8);
                return body.contains("\"serverTimestamp\"") ? null
                        : "心跳响应里没有 serverTimestamp（载荷字段名与引擎不一致？）：" + preview(body);
            }
            PbCodec codec = laneCodec;
            if (codec == null) {
                return "泳道模式未加载 proto 夹具（内部错误：main 里应先 loadLaneCodec）";
            }
            int cmdLength = responseBody.length == 0 ? 0 : (responseBody[0] & 0xFF);
            if (responseBody.length < 1 + cmdLength) {
                return "CmdPb 响应帧太短，读不出 cmd：body=" + responseBody.length + " 字节";
            }
            String cmd = new String(responseBody, 1, cmdLength, StandardCharsets.US_ASCII);
            if (!OwnEngineLaneProtocol.CMD.equals(cmd)) {
                return "CmdPb 响应的 cmd 不是 " + OwnEngineLaneProtocol.CMD + "，而是 " + cmd;
            }
            byte[] protobuf = new byte[responseBody.length - 1 - cmdLength];
            System.arraycopy(responseBody, 1 + cmdLength, protobuf, 0, protobuf.length);
            int sentValue;
            int echoedValue;
            try {
                sentValue = codec.decodeRequest(OwnEngineLaneProtocol.CMD, requestPayload)
                        .getInt(OwnEngineLaneProtocol.FIELD_VALUE);
                echoedValue = codec.decodeResponse(OwnEngineLaneProtocol.CMD, protobuf)
                        .getInt(OwnEngineLaneProtocol.FIELD_VALUE);
            } catch (RuntimeException e) {
                return "CmdPb 载荷解不开（cmd=" + OwnEngineLaneProtocol.CMD + "）：" + e;
            }
            return echoedValue == sentValue + 1 ? null
                    : "回显值不对：发出 " + sentValue + "，期望 " + (sentValue + 1) + "，收到 " + echoedValue;
        }
    }

    /** 心跳消息的类型字节，与引擎 {@code MessageTypes.PING_PONG} 一致。 */
    private static final byte PINGPONG_MESSAGE_TYPE = 3;

    /**
     * 本轮的上行帧长上限（写进 {@code engine.yaml} 的 {@code tcpInByteNumLimit}）。
     * <p>
     * 提到常量是因为它有三个用处：① 写配置；② 校验 {@code --payload} 不会让帧长超过它
     * （超过时引擎直接拒收 —— TCP 上断连、UDP 上<b>每个数据报都被丢弃</b>，现象都是"没有响应"，
     * 而报错信息不会指出是载荷太大）；③ UDP 链路的接收缓冲大小（见 {@link #RECEIVE_BUFFER_BYTES}）。
     * <p>
     * 可以用 {@code --inByteNumLimit} 覆盖，<b>对 UDP 有意义</b>：引擎侧的
     * {@code udp.maxDatagramBytes} 自动值 = {@code 4 + 这个值}，于是"每次读分配多大的缓冲"
     * 跟着它走 —— 65536 会让每个数据报的读都分配 64KB。实测数字与取值建议见
     * windowbench 的 copilot-instructions §十一·二。
     */
    private static final int DEFAULT_IN_BYTE_NUM_LIMIT = 65536;

    /**
     * 本轮实际使用的帧长上限（默认 {@link #DEFAULT_IN_BYTE_NUM_LIMIT}）。
     * <p>
     * 用静态字段而不是一路传参：本工具<b>一个进程只跑一轮</b>（与 {@link #laneCodec} 同一个理由），
     * 而它要被"写配置 / 校验载荷 / UDP 接收缓冲"三处读到 —— 传参会多出三条参数链却换不到隔离。
     */
    private static int inByteNumLimit = DEFAULT_IN_BYTE_NUM_LIMIT;

    /**
     * 丢包代理的种子（固定值）。
     * <p>
     * 固定而不是随机：{@link UdpLossProxy} 的丢包序列只由"种子 + 客户端端口"决定，
     * 于是"1% 丢的包"是"5% 丢的包"的子集 —— 跨档位对比时差异只来自"多丢了哪些包"，
     * 而不是"换了一批随机数"。客户端端口每轮都不同，所以跨<b>运行</b>仍有随机性（这是要的）。
     */
    private static final long LOSS_SEED = 20261015L;

    /**
     * UDP 链路的接收缓冲（字节）：要装下"最大合法帧"= 4 字节长度前缀 + 1 字节类型 + 载荷上限。
     * <p>
     * 与引擎侧 {@code udp.maxDatagramBytes} 的"自动值"同口径（都是 {@code 4 + inByteNumLimit}）。
     * 设小了会让大响应被内核静默截断（{@link UdpLink#receiveBody} 会因此报"长度前缀与实到字节数不一致"）。
     */
    private static int receiveBufferBytes() {
        return 4 + inByteNumLimit;
    }

    /**
     * 被测引擎的位置：本进程内，还是另一个进程（可能另一台机器）。
     *
     * <p>
     * <b>为什么是显式开关而不是"给了 --port 就当外部"</b>：两种位置下工具的<b>职责不同</b> ——
     * {@code in-process} 时它负责挑端口、写配置、应用系统属性、并读引擎内部计数；
     * {@code external} 时这些都不可得（配置归启动引擎的一方，内部计数本工具读不到）。
     * 让"哪些前提/哪些数字不可得"由参数决定，比由"端口是否给了"隐式决定更容易把报告读对。
     */
    private enum EngineLocation {
        /** 引擎由本工具在<b>本进程</b>启动（默认，与 2026-10-12 起的留底同口径）。 */
        IN_PROCESS("in-process", "进程内启动"),
        /** 引擎<b>已经</b>在别处跑着：本工具不启动、不关闭、不写它的配置，只连 {@code --host:--port}。 */
        EXTERNAL("external", "进程外（已由别处启动）");

        final String id;
        final String description;

        EngineLocation(String id, String description) {
            this.id = id;
            this.description = description;
        }

        static EngineLocation of(String raw) {
            for (EngineLocation location : values()) {
                if (location.id.equals(raw)) {
                    return location;
                }
            }
            throw new IllegalArgumentException("--engine 只支持 in-process 或 external，收到：" + raw);
        }
    }

    /**
     * 链路种类：决定"帧怎么送达"（传输层）。
     *
     * <p>
     * <b>为什么是独立维度而不是并进 {@link LoadMode}</b>：负载模式决定"发什么帧、断言什么响应"
     * （协议层），链路种类决定"怎么送"（传输层）—— 两者正交（{@code pingpong+udp} 与
     * {@code lane+udp} 都是合法组合）。并进一个枚举会让组合数翻倍，还会让
     * "发了心跳却按 admin 断言"那类错误少一道防线。
     *
     * <p>
     * <b>两种链路的数字不可直接混比</b>（与"两种 mode 不可混比"同一个道理）：UDP 上没有重传，
     * 一次丢包就是一次永久失败；TCP 上丢包由内核重传保底、只表现为延迟尖刺。
     * 口径差别写在 {@link Link#continueAfterTimeout()} 与报告结论里。
     */
    private enum TransportKind {
        /** 裸 TCP 长连接（一条连接一个 {@link java.net.Socket}）。 */
        TCP("tcp", "裸 TCP"),
        /**
         * 裸 UDP（一条连接一个本地端口，一个数据报一条完整帧）。
         * <p>
         * <b>与引擎侧的约定必须一致</b>：一个数据报必须落在帧边界上，否则引擎会<b>丢弃该数据报</b>
         * 并计入 {@code droppedMalformedDatagrams}（<b>不关会话</b>，见引擎文档 §二十·八 的 D8）。
         * 所以这里一条消息一次 {@code send}，且收到的每个数据报必须恰好是整数条完整帧
         * （见 {@link UdpLink}）。<b>失败模式是"这条消息没了"</b>，而不是断线。
         */
        UDP("udp", "裸 UDP（一个数据报一条帧）"),
        /**
         * KCP（可靠有序的 UDP，2026-10-17 加）：一条连接一个本地端口 + 一个 conv。
         * <p>
         * <b>与裸 UDP 的口径差别</b>：KCP 会重传，所以“等超时”是<b>真故障</b>（不是丢包计数）——
         * 见 {@link KcpLink#continueAfterTimeout()}。它的价值在丢包链路上：同样的丢包率下，
         * 裸 UDP 丢掉的帧就没了，KCP 会补回来（代价是 p99 约多一个 RTT）。
         * <p>
         * <b>仍然要认领</b>：与裸 UDP 共用同一套凭证（引擎侧同一张 {@code UdpClaimRegistry}），
         * 认领帧作为<b>第一条 KCP 消息</b>发出。
         */
        KCP("kcp", "KCP（可靠有序的 UDP，一条消息一条帧）");

        final String id;
        final String description;

        TransportKind(String id, String description) {
            this.id = id;
            this.description = description;
        }

        /** 是否属于“UDP 家族”（裸 UDP / KCP）：都需要认领、都能用丢包代理。 */
        boolean isDatagram() {
            return this == UDP || this == KCP;
        }

        /** 是否需要“先经可靠通道登录拿凭证再认领”。 */
        boolean usesClaim() {
            return isDatagram();
        }

        /**
         * 是否<b>可靠有序</b>（TCP / KCP）：{@code --in-flight} 的配对靠"响应按发送顺序回来"，
         * 只有这两种链路成立。裸 UDP 会乱序与丢包 —— 那个假设一破，延迟数字就变成随机的。
         */
        boolean isReliableOrdered() {
            return this == TCP || this == KCP;
        }

        static TransportKind of(String raw) {
            for (TransportKind kind : values()) {
                if (kind.id.equals(raw)) {
                    return kind;
                }
            }
            throw new IllegalArgumentException("--transport 只支持 tcp、udp 或 kcp，收到：" + raw);
        }
    }

    /**
     * <b>本机用的是哪个传输实现</b>（epoll / NIO），写进留底，让数字能跨环境比较。
     * <p>
     * <b>为什么必须记</b>：开发机是 Windows（没有 epoll → NIO），生产是 Linux（有 epoll → 原生传输），
     * 两者的吞吐与延迟**不可直接比较**（同一套代码、同一组参数，Windows 上的 NIO 通常更慢）。
     * 留底里只写"OS=Windows"还不够 —— Linux 上也可能因为原生库 classifier 与架构不一致而回退 NIO，
     * 那种情况从 OS 那一行完全看不出来。
     * <p>
     * <b>为什么用反射而不是直接 import</b>：`io.netty.transport.classes.epoll` 是**引擎**的依赖，
     * 本模块的 {@code module-info} 没有（也不该）{@code requires} 它 —— 自动模块名随 jar 文件名变，
     * 多一条 requires 就多一处"改依赖文件名就编译不过"的耦合。
     * 本工具在 classpath 上运行，反射能拿到同一个类。
     */
    private static String transportImplLabel() {
        // 先看用户有没有强制（2026-10-27 加）：`--transport-impl=nio` 在 Linux 上会走 NIO，
        // 而下面那套"探测 epoll 可用性"只会说 epoll —— 报告与实际的实现不一致，
        // 而这一行正是读报告的人判断"这组数属于哪种实现"的唯一依据。
        String requested = System.getProperty(SystemPropertyKeys.TRANSPORT_IMPL, "auto");
        String normalized = requested == null ? "auto" : requested.trim().toLowerCase(java.util.Locale.ROOT);
        if ("nio".equals(normalized)) {
            return "NIO（强制：--transport-impl=nio）";
        }
        if ("epoll".equals(normalized)) {
            return "epoll（强制：--transport-impl=epoll）";
        }
        try {
            Class<?> epoll = Class.forName("io.netty.channel.epoll.Epoll");
            boolean available = (Boolean) epoll.getMethod("isAvailable").invoke(null);
            if (available) {
                return "epoll（Linux 原生传输）";
            }
            Object cause = epoll.getMethod("unavailabilityCause").invoke(null);
            return "NIO（epoll 不可用：" + (cause == null ? "Netty 未给出原因" : cause) + "）";
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "未知（无法探测 epoll：" + e + "）";
        }
    }

    /**
     * 解析 KCP 参数（{@code --kcp-mtu} / {@code --kcp-interval} / {@code --kcp-fast-resend} /
     * {@code --kcp-nodelay}），复用引擎侧 {@link KcpParameters#from} 做校验。
     * <p>
     * <b>为什么复用引擎的校验而不是自己写</b>：两套校验必然漂移，而漂移的表现是
     * "工具放行了、引擎启动期失败"（或反过来）—— 前者浪费一次完整运行，后者更糟：
     * 工具静默按默认值跑，报告里却写着"我调过参数"。
     * <p>
     * <b>为什么只支持这四项</b>：它们是"值多少钱"最可能有差别的四个（{@code interval} 决定
     * 刷新节拍、{@code fastResend} 决定丢包后多久补发、{@code nodelay} 决定 RTO 下限、
     * {@code mtu} 决定分段数与每包开销）。{@code sndWnd}/{@code rcvWnd} 没放进来：
     * 本工具的负载是"一请求一响应"，窗口不会成为瓶颈，加了只会让人以为它测过。
     *
     * @param transport 链路：非 {@code kcp} 时给了这些参数必须报错（静默忽略 = 假前提）
     */
    private static KcpParameters parseKcpParameters(Map<String, String> options, TransportKind transport) {
        KcpConfig config = new KcpConfig();
        boolean any = false;
        if (options.containsKey("kcp-mtu")) {
            config.setMtu(intOf(options, "kcp-mtu", 0));
            any = true;
        }
        if (options.containsKey("kcp-interval")) {
            config.setInterval(intOf(options, "kcp-interval", 0));
            any = true;
        }
        if (options.containsKey("kcp-fast-resend")) {
            config.setFastResend(intOf(options, "kcp-fast-resend", 0));
            any = true;
        }
        if (options.containsKey("kcp-nodelay")) {
            config.setNodelay(intOf(options, "kcp-nodelay", 0));
            any = true;
        }
        if (any && transport != TransportKind.KCP) {
            throw new IllegalArgumentException("--kcp-mtu / --kcp-interval / --kcp-fast-resend / --kcp-nodelay "
                    + "只对 --transport=kcp 有意义：" + transport.id + " 链路没有 KCP 参数这一层。"
                    + "静默忽略会让「我以为在测调过的参数」变成一条假前提。");
        }
        try {
            return KcpParameters.from(any ? config : null, "windowbench-client");
        } catch (IllegalStateException e) {
            // 引擎侧越界也是这个异常；统一转成"参数错误"，让它在建目录/起引擎之前就失败。
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /**
     * 把命令行里的<b>密钥</b>替换成 {@code ****} 再写进 {@code meta.txt}。
     * <p>
     * <b>为什么只脱敏这一个参数</b>：{@code --kcp-aead-key} 是唯一的密钥输入；其余参数
     * （端口/连接数/丢包率）都是复现实验必需的。{@code engine-config/transport.yaml} 里
     * <b>仍然</b>保留密钥（引擎要读它才能复现），那是刻意的取舍 —— 所以留底目录不要外传。
     */
    private static String[] redactSecrets(String[] args) {
        String[] copy = args.clone();
        for (int i = 0; i < copy.length; i++) {
            if (copy[i] != null && copy[i].startsWith("--kcp-aead-key=")) {
                copy[i] = "--kcp-aead-key=****";
            }
        }
        return copy;
    }

    /**
     * 历史表与结果目录里的链路标识：KCP 加密时带 {@code +aead} 后缀。
     * <p>
     * <b>为什么必须区分</b>：加密会改变吞吐（实测 18 004 → 10 630 往返/秒），
     * 而 {@code windows-history.tsv} 的 {@code transport} 列若都写 {@code kcp}，
     * 同一张表里就混着两种口径 —— 读的人会把“加密的代价”读成“这次机器慢”。
     */
    private static String transportLabel(TransportKind transport) {
        if (transport != TransportKind.KCP || kcpAead == null) {
            return transport.id;
        }
        // 每会话密钥与全局 PSK 的<b>数据路径完全相同</b>（同一把 AES-GCM、同一份线上格式），
        // 所以吞吐不该有差异 —— 分开标注是为了让"这条数字用的是哪种密钥口径"可回查，
        // 而不是因为它是另一个性能档位。
        return kcpAeadPerSession ? transport.id + "+aead-session" : transport.id + "+aead";
    }

    /**
     * 泳道模式的 protobuf 编解码器（进程级池已由它加载）。
     * <p>
     * 用静态字段而不是一路传参：本工具<b>一个进程只跑一种模式一次</b>（main 的用法就是这样），
     * 而 {@link LoadMode} 是枚举、拿不到实例字段。把它传进 {@code drive} 会多一条参数链，
     * 却换不到任何隔离收益。值为 {@code null} 时说明"泳道模式忘了加载测试样例"，
     * 这种情况会以一条明确的失败原因暴露（见 {@code LoadMode.failureReason}）。
     */
    private static PbCodec laneCodec;

    /**
     * 本轮的 KCP AEAD 加密层；{@code null} = 明文。
     * <p>
     * 与 {@link #claimCodec} 同一个理由（一个进程只跑一轮）：{@link #openLink} 与
     * {@link #writeEngineConfig} 都要读它，而 {@code Link} 是静态工厂。密钥本身不落日志。
     */
    private static KcpAead kcpAead;

    /** 密钥的 hex 文本（只用来写引擎配置；<b>不要</b>写进报告/日志）。 */
    private static String kcpAeadKeyHex;

    /**
     * 本轮的 KCP 参数（{@code null} = 还没解析；解析后必然非 {@code null}）。
     * <p>
     * <b>客户端与服务端必须同源</b>：引擎按 {@code transportEngines[].kcp} 建会话，客户端必须用
     * <b>同一组</b>参数建 {@link KcpConnection}（尤其是 {@code mtu} —— 它同时是引擎的接收缓冲上限，
     * 客户端发得比它大就会被截断成半截分段，现象是"发了但服务端永远收不齐"）。
     * 所以这里只解析一次，然后<b>同时</b>传给 {@link KcpLink} 和写进留底配置。
     * <p>
     * 与 {@link #kcpAead} 同一个理由用静态字段（一个进程只跑一轮）。
     */
    private static KcpParameters kcpParams;

    /**
     * 每条连接<b>同时</b>保持多少条请求在途（{@code --in-flight}，默认 1 = 串行"发一条等一条"）。
     * <p>
     * <b>为什么需要这个旋钮</b>：串行模型在物理上把吞吐钉在 {@code 1/RTT}，
     * 吞吐上不去时读不出"是服务端不行"还是"模型串行"。真实客户端会同时有多条上行在途。
     * <p>
     * <b>只对可靠有序链路（TCP / KCP）有效</b>：配对靠"响应按发送顺序回来"，
     * 裸 UDP 会乱序/丢包，那个假设不成立（它的"最新优先"语义由 broadcast 的 state 表达）。
     */
    private static int inFlight = 1;

    /**
     * 上行帧的压缩阈值（{@code --compress-min-bytes}，默认 <b>0 = 关闭</b>）。
     * <p>
     * <b>默认必须是 0</b>：这是 base 线，历史留底里的字节数与吞吐必须与"开了这个功能之后"仍可比 ——
     * 关着时 {@link MessageCodec#maybeCompress} 原样返回明文帧（逐字节一致）。
     * <p>
     * 打开之后也<b>不是每帧都压</b>：内层体要够大（{@code >= 这个值}），且压完真的更小
     * （{@code compressed + 5 < inner}），否则回落明文。判据见 {@code MessageCodec#worthCompressing}。
     */
    private static int compressMinBodyBytes;

    /**
     * 服务端出站压缩（{@code --server-compression}，默认 <b>{@link CompressionConfig#DISABLED}</b>）。
     * <p>
     * 它<b>只影响服务端把响应压回去</b>，而且还有第二道闸：只有"客户端用 103 发过请求"的会话才会被压
     * （{@code SessionImpl.peerSupportsCompression()}，"响应跟随请求"）。
     * 所以"服务端先上线"不会改变任何老客户端的字节 —— 这正是灰度第一步要验的事。
     * <p>
     * 用引擎自己的配置类存这一份，而不是把四个 int 各存一遍：写 {@code transport.yaml} 时
     * 直接取它的 getter，<b>取值校验也走它的 {@code validate()}</b> —— 区间只有一份定义，
     * 工具这边不会出现"引擎拒收的取值、工具却放行"。
     * <p>
     * 引擎侧唯一的入口是<b>端点级</b>配置（{@code transportEngines[].compression}），
     * 所以这一项总是连同 {@code transport.yaml} 一起写出（见 {@code writeEngineConfig}）。
     */
    private static CompressionConfig serverCompression = CompressionConfig.DISABLED;

    /**
     * 压缩<b>真的发生了</b>的证据（上行/下行各自的"总帧数 / 压缩帧数"，全轮累计）。
     * <p>
     * <b>为什么必须有</b>：只看"失败=0"证明不了压缩通路通 —— 压缩判据可以一次都没触发
     * （阈值太高、压不动、服务端那个会话没被标成"支持压缩"），结果是一份看起来完全正常的
     * 明文留底，而报告上写着"两端全开"。所以每轮结束都要给出<b>压缩帧占比</b>：
     * 上行占比 0% = 客户端根本没压；下行占比 0% = 服务端没把响应压回来（"响应跟随请求"没生效）。
     * <p>
     * 只在对应开关打开时才累加（关着时热路径上连一次原子自增都不做，base 线不受影响）。
     */
    private static final java.util.concurrent.atomic.AtomicLong uplinkFrames =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong uplinkCompressedFrames =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong downlinkFrames =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong downlinkCompressedFrames =
            new java.util.concurrent.atomic.AtomicLong();
    /**
     * 下行明文帧体的最大字节数（只在服务端压缩打开时更新）。
     * <p>
     * <b>它是"下行 0% 到底是故障还是判据"的唯一分辨依据</b>：服务端只在
     * {@code minBodyBytes <= 体 < maxCompressBytes} 且 {@code compressed + 5 < 体} 时才压。
     * 本轮两种负载模式的响应体都只有十几到几十字节（心跳是 {@code {"serverTimestamp":..}}，
     * 泳道是 {@code BenchLaneResponse{value}}），全都低于默认 512 —— 那时下行 0% 是<b>正确行为</b>，
     * 而不是"响应跟随请求没生效"。没有这个最大值，两种解释在报告里长得一模一样。
     */
    private static final java.util.concurrent.atomic.AtomicInteger downlinkMaxBodyBytes =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * 服务端侧压缩指标（只在 {@code --server-compression=true} 且 in-process 时注册并累加）。
     * <p>
     * <b>为什么客户端计数不够</b>：T1 的三组对照里，b 组（服务端开、客户端不发 103）的核心判据是
     * "服务端 {@code onCompressedFrame} 计数为 <b>0</b>" —— 这句话只有服务端自己知道，
     * 客户端看到的"全是明文"也可能是别的原因。c 组则要求 {@code ok=true} 稳定上涨且
     * {@code ok=false} 为 0（非 0 = 对端实现与协议不符，见 {@code EngineMetrics} 的 javadoc）。
     * <p>
     * 它同时是 T2（"把 EngineMetrics 变成一个能直接看的样例"）的现成动机：这里只是一段
     * 四行原子自增，就能把"灰度判据"变成报告里的一行数字。
     */
    private static final AtomicLong serverCompressedFramesOk = new AtomicLong();
    private static final AtomicLong serverCompressedFramesRejected = new AtomicLong();
    private static final AtomicLong serverCleartextCmdPb = new AtomicLong();
    private static final AtomicLong serverOutboundBytes = new AtomicLong();

    /**
     * 客户端可以连的端点端口（KCP 多端点时长度 &gt; 1）。
     * <p>
     * <b>为什么需要它</b>：KCP 端点 = 一条 {@code DatagramChannel} = <b>一个 EventLoop 线程</b>，
     * 单端点吞吐上限实测 22~25k 往返/秒且与连接数无关（见 windowbench 文档 §十一·二·六）。
     * 要验证"多端点能线性扩容"，客户端必须把连接**分散到多个端口**上 —— 每个端口一个引擎端点、
     * 各自独立的 EventLoop。
     * <p>
     * 分配方式是 {@code connIndex % length}（取模）：它保证每个端点拿到的连接数尽可能均匀，
     * 而且是**确定的** —— 同一份参数跑两遍，第 i 条连接连的端口完全一样（结论可复现）。
     */
    private static int[] endpointPorts = new int[]{0};

    /** 第 {@code connIndex} 条连接该连哪个端口（多端点时按取模分散）。 */
    private static int portForConnection(int connIndex) {
        return endpointPorts[Math.floorMod(connIndex, endpointPorts.length)];
    }

    /**
     * 认领的成败计数（每次"一条连接认领一次"记一笔）。
     * <p>
     * <b>为什么要单独计数</b>：认领失败会让那条连接<b>一个请求都没发</b>，它混在
     * {@code errors} 里与"链路丢了包"完全一样，而两者的处置相反 —— 前者要调
     * {@code claimTimeoutMS}（或换链路），后者要查容量。调 {@code claimTimeoutMS} 的
     * 实验里，这两个数就是因变量。
     */
    private static final java.util.concurrent.atomic.AtomicInteger claimsOk =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger claimsFailed =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * 认领过程的三个观测量：收到 {@code EXPIRED} 的次数、成功一次用了几轮（每轮 = 重新登录换新票）、
     * 成功一次发了几次认领帧。
     * <p>
     * <b>为什么需要它们</b>：{@code claimTimeoutMS} 是"票的有效期"，它的作用不是"能不能成功"
     * （重试能救回来），而是"要重试几轮"。只测"成功/失败"看不出差别 —— 实测 20% 丢包下
     * 5s 与 30s 都是 8/8 成功，但轮次与耗时差一个量级。这三个数才是调参的因变量。
     */
    private static final java.util.concurrent.atomic.AtomicInteger claimsExpired =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger claimRoundsUsed =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger claimFramesSent =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * 是否用<b>每会话密钥</b>（{@code --kcp-aead-per-session=true}）：PSK 只作为 HKDF 的根，
     * 业务数据报用（PSK, 登录凭证）派生出来的那把钥匙。
     * <p>
     * <b>为什么它必须与引擎侧配置成对出现</b>：派生发生在服务端 {@code completeLogin} 里，
     * 客户端只能从登录回回来的 16 字节凭证算出同一把钥匙。两边只要一边没开，
     * 现象都是"认领永远超时"（服务端解不开客户端的数据报，或反过来），
     * 所以引擎配置里也写了 {@code perSessionKeys: true}，留底目录能自证这轮用的是哪种口径。
     */
    private static boolean kcpAeadPerSession;

    /**
     * UDP 链路用的"测试登录"编解码器（与 {@link #laneCodec} 并列、同一个理由：本工具
     * 一个进程只跑一轮）。{@code --transport=udp} 时必然非 {@code null}。
     */
    private static PbCodec claimCodec;

    /**
     * 广播测试样例的编解码器（{@code --mode=broadcast} 才加载）。
     * <p>
     * 与 {@link #claimCodec} / {@code laneCodec} 同一个理由：{@link PbCodec#load} 会
     * <b>替换</b>进程级的 {@code ProtobufDescriptorPool}，所以一次运行只加载一种测试样例的映射
     * （广播模式本来也不需要泳道/认领的编解码器之外的东西 —— 认领那套仍然要，见下）。
     */
    private static PbCodec broadcastCodec;

    /**
     * UDP 链路里"测试登录"要连的 <b>TCP</b> 端口。
     * <p>
     * <b>为什么 UDP 模式需要两个端口</b>：引擎的 {@code transportEngines} 不允许两个端点配
     * 同一个端口号（{@code TransportManager.createTransportEngines} 会启动期报错），
     * 而"登录签发凭证"必须在<b>可靠通道</b>（TCP）上发生 —— 所以 UDP 基准的配置里有两个端点，
     * 而它们的端口必须不同。
     * <p>
     * 取值：进程内模式由本工具挑一个空闲 TCP 端口；外部模式必须由 {@code --claim-port} 给
     * （引擎已经在跑，本工具挑不了）。
     */
    private static int claimTcpPort = -1;

    private RunOwnEngineBaseline() {
    }

    public static void main(String[] args) throws Exception {
        try {
            runBaseline(args);
        } catch (PreconditionFailure e) {
            // 前提没满足（引擎起不来 / 连不上）：留底里已经写了结论，这里把退出码也变成失败 ——
            // 否则脚本看到 exit 0 会以为"跑成功了"，而实际上一个数字都没有。
            // 用"未捕获异常"而不是 System.exit(1)：两者都让 JVM 退出码为 1，但 System.exit 会连带
            // 杀掉<b>测试 JVM</b>（用例里反射调 main 时表现为"Tests run: 0"，看不出是谁退的），
            // 而抛异常在测试里被反射调用捕获、在生产里由 JVM 打栈并以 1 退出。
            System.err.println("[FAIL] " + e.getMessage());
            throw e;
        }
    }

    /**
     * 前提不满足（而不是"压测跑出坏数字"）：本次不产出任何数字，退出码 1。
     * <p>
     * 用异常而不是 {@code return} 是为了让 try-with-resources 正常关闭留底（{@code RunRecorder}）——
     * 在 try 里直接 {@code System.exit} 会跳过关闭，留底可能不完整。
     */
    private static final class PreconditionFailure extends RuntimeException {
        PreconditionFailure(String message) {
            super(message);
        }
    }

    private static void runBaseline(String[] args) throws Exception {
        // 必须在任何 actor 类加载之前打开：模块额度与背压的 peak/denied 只在观测打开时采集，
        // 而"没采集"与"没发生"在读数上都是 0 —— 不开观测，留底里的 laneDenied 会被读成
        // "额度没拦过"（假结论），而实际可能是"根本没在数"。开销是每 60 秒一行日志。
        System.setProperty("com.zyd.game.actor.observe", "true");
        Map<String, String> options = parse(args);
        // 这三个字段是"一个进程只跑一轮"的静态状态，而参数用例会用反射反复调 main ——
        // 每轮开头清一次，否则上一轮给的 --kcp-aead-key 会漏到这一轮
        // （现象是"没给钥匙却报派生失败"，读的人会以为是参数校验写错了）。
        kcpAead = null;
        kcpAeadKeyHex = null;
        kcpAeadPerSession = false;
        kcpParams = null;
        inFlight = 1;
        // 帧压缩的开关每轮也归零：本工具一个进程只跑一轮，但用例会反射调 main 多次，
        // 上一轮的 --compress-min-bytes 漏到下一轮就是"没给参数却压了帧"（base 线悄悄变了）。
        compressMinBodyBytes = 0;
        serverCompression = CompressionConfig.DISABLED;
        uplinkFrames.set(0);
        uplinkCompressedFrames.set(0);
        downlinkFrames.set(0);
        downlinkCompressedFrames.set(0);
        downlinkMaxBodyBytes.set(0);
        serverCompressedFramesOk.set(0);
        serverCompressedFramesRejected.set(0);
        serverCleartextCmdPb.set(0);
        serverOutboundBytes.set(0);
        endpointPorts = new int[]{0};
        claimsOk.set(0);
        claimsFailed.set(0);
        claimsExpired.set(0);
        claimRoundsUsed.set(0);
        claimFramesSent.set(0);
        LoadMode mode = LoadMode.of(options.getOrDefault("mode", LoadMode.PINGPONG.id));
        TransportKind transport = TransportKind.of(options.getOrDefault("transport", TransportKind.TCP.id));
        EngineLocation location = EngineLocation.of(options.getOrDefault("engine", EngineLocation.IN_PROCESS.id));
        applyTransportImpl(options, location);
        String host = options.getOrDefault("host", "127.0.0.1");
        int requestedPort = intOf(options, "port", 0);
        if (location == EngineLocation.EXTERNAL && requestedPort <= 0) {
            // 外部模式下本工具不启动引擎，也就没法替你挑端口 —— 缺了它连"连哪去"都不知道，
            // 早失败好过跑出一份全是失败的留底。
            throw new IllegalArgumentException("--engine=external 时必须给 --port=<引擎监听端口>"
                    + "（外部模式下本工具不启动引擎，无法替你挑端口）");
        }
        int[] sweep = intList(options, "sweep", new int[]{intOf(options, "conns", 32)});
        int durationSec = intOf(options, "duration", 10);
        int warmupSec = intOf(options, "warmup", 2);
        int payloadBytes = intOf(options, "payload", 64);
        int timeoutMs = intOf(options, "timeout", 3000);
        int repeat = intOf(options, "repeat", 1);
        if (repeat < 1) {
            throw new IllegalArgumentException("--repeat 必须 >= 1，收到 " + repeat);
        }
        inByteNumLimit = intOf(options, "inByteNumLimit", DEFAULT_IN_BYTE_NUM_LIMIT);
        if (inByteNumLimit < 16) {
            throw new IllegalArgumentException("--inByteNumLimit=" + inByteNumLimit
                    + " 太小：它是引擎的上行帧长上限（帧至少 4 字节长度前缀 + 1 字节类型），"
                    + "小于 16 连心跳都收不下。");
        }
        // UDP 链路的"测试登录"端口（可靠通道）：见 claimTcpPort 的注释。
        int requestedClaimPort = intOf(options, "claim-port", 0);
        // 广播模式的语义与帧率：只在 --mode=broadcast 下有意义。
        String rawSemantics = options.get("semantics");
        int frameRateHz = intOf(options, "frame-rate", DEFAULT_FRAME_RATE_HZ);
        if (mode == LoadMode.BROADCAST) {
            if (!transport.isDatagram()) {
                // 广播模型的核心是"帧会丢、丢了由下一帧覆盖（或补发）"。TCP 上丢帧不可能发生
                // （内核重传保底），于是丢帧率恒 0、补帧恒 0 —— 那测出来的不是"可靠有多贵"，
                // 而是"TCP 有多可靠"（已知）。静默允许它会让两种语义的对比失去意义。
                throw new IllegalArgumentException("--mode=broadcast 只支持 --transport=udp 或 kcp："
                        + "这个模型要测的是「数据报会丢」，而 TCP 的内核重传会让丢帧率恒为 0 —— "
                        + "那时帧同步与状态同步测出来一模一样，对比就没有意义了。");
            }
            if (frameRateHz < 1 || frameRateHz > MAX_FRAME_RATE_HZ) {
                throw new IllegalArgumentException("--frame-rate 必须在 1.." + MAX_FRAME_RATE_HZ
                        + " 之间（Hz），收到 " + frameRateHz + "：帧率是这一轮负载的定义，"
                        + "不是「越大越好」—— 超过千赫兹时服务端的定时器精度本身就成了瓶颈。");
            }
        } else if (options.containsKey("semantics")) {
            throw new IllegalArgumentException("--semantics 只对 --mode=broadcast 有意义："
                    + "pingpong/lane 是「一请求一响应」，没有「最新优先 / 可靠有序」这个区分。");
        } else if (options.containsKey("frame-rate")) {
            throw new IllegalArgumentException("--frame-rate 只对 --mode=broadcast 有意义："
                    + "另两种模式的节奏由客户端决定（发一条等一条），没有服务端帧率这个概念。");
        }
        OwnEngineBroadcastProtocol.Semantics semantics = rawSemantics == null
                ? OwnEngineBroadcastProtocol.Semantics.STATE
                : OwnEngineBroadcastProtocol.Semantics.of(rawSemantics);
        if (transport.usesClaim()) {
            if (location == EngineLocation.EXTERNAL && requestedClaimPort <= 0) {
                throw new IllegalArgumentException("--transport=" + transport.id + " --engine=external 时必须给 "
                        + "--claim-port=<引擎的 TCP 端口>：UDP/KCP 会话必须先经可靠通道（TCP）登录拿到认领凭证，"
                        + "而引擎已经在别处跑着，本工具挑不了那个端口。"
                        + "引擎侧的配置模板（含两个端点）已随上次结果写在 engine-config/。");
            }
            if (requestedClaimPort < 0) {
                throw new IllegalArgumentException("--claim-port 不能为负数，收到 " + requestedClaimPort);
            }
        } else if (requestedClaimPort > 0) {
            throw new IllegalArgumentException("--claim-port 只对 --transport=udp 或 kcp 有意义："
                    + "TCP 链路的登录就走被测的那条连接，不需要第二个端口。");
        }
        // 认领窗口（引擎侧 udp/kcp.claimTimeoutMS）：0/缺省 = 不写这个键，用引擎默认 5000ms。
        // 它同时是"凭证有效期"与"未认领会话的回收超时"，也是丢包链路上最容易偏紧的那个值
        // （重试预算 = CLAIM_ROUNDS × CLAIM_ATTEMPTS × --timeout，很容易超过 5s）。
        int claimTimeoutMs = intOf(options, "claim-timeout-ms", 0);
        if (options.containsKey("claim-timeout-ms")) {
            if (!transport.usesClaim()) {
                throw new IllegalArgumentException("--claim-timeout-ms 只对 --transport=udp 或 kcp 有意义："
                        + "TCP 链路的会话由连接本身标识，没有「认领」这个动作，"
                        + "引擎也没有 tcp.claimTimeoutMS 这个键。静默忽略会让「我以为调过认领窗口」"
                        + "变成一条假前提。");
            }
            if (claimTimeoutMs <= 0) {
                throw new IllegalArgumentException("--claim-timeout-ms 必须为正数（毫秒），收到 " + claimTimeoutMs
                        + "：它是认领凭证的有效期，非正数在引擎侧也会启动期失败（引擎不肯静默按默认值跑，"
                        + "因为那会让这条安全参数看起来生效了、实际宽了 5 秒）。");
            }
        }
        // 出现 --loss 就起丢包代理（哪怕给的是 0）—— "给了 0" 是有用的对照组：
        // 它量的是"代理这一跳本身的开销"，否则无法把丢包的影响与多一跳的影响分开。
        Double lossPercent = null;
        if (options.containsKey("loss")) {
            try {
                lossPercent = Double.valueOf(options.get("loss").trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--loss 不是数字：" + options.get("loss"), e);
            }
            if (lossPercent < 0 || lossPercent >= 100) {
                throw new IllegalArgumentException("--loss 必须在 [0,100) 之间，收到 " + lossPercent);
            }
            if (!transport.isDatagram()) {
                throw new IllegalArgumentException("--loss 只对 --transport=udp 或 kcp 有意义："
                        + "UDP 上丢掉一个数据报就是「网络丢了一个包」，而 TCP 上丢掉一段字节是"
                        + "破坏字节流（上层看到协议错误，不是丢包）—— TCP 的丢包要内核层（netem）才能模拟。"
                        + "见 UdpLossProxy 的类注释。");
            }
        }
        // KCP 的 AEAD 加密（默认关闭；给了 key 就必须生效 —— 与引擎侧同一条红线）。
        String rawAeadKey = options.get("kcp-aead-key");
        int rawAeadKeyId = intOf(options, "kcp-aead-key-id", 0);
        if (options.containsKey("kcp-aead-key")) {
            if (transport != TransportKind.KCP) {
                throw new IllegalArgumentException("--kcp-aead-key 只对 --transport=kcp 有意义："
                        + "AEAD 是 KCP 数据报的加密层，TCP 有自己的 TLS、裸 UDP 没有可靠层。"
                        + "静默忽略会让「我以为在测加密链路」变成一条假前提。");
            }
            if (rawAeadKey == null || rawAeadKey.trim().isEmpty()) {
                throw new IllegalArgumentException("--kcp-aead-key 不能为空：它必须是 32 字节密钥的 hex"
                        + "（" + KcpAead.requiredHexChars() + " 个字符）。");
            }
            try {
                kcpAead = KcpAead.fromHex(rawAeadKey, rawAeadKeyId > 0 ? rawAeadKeyId : null, "windowbench");
            } catch (IllegalStateException e) {
                // 转成参数错误：本工具的"参数错误"统一是 IllegalArgumentException（早于建目录/起引擎）。
                throw new IllegalArgumentException(e.getMessage(), e);
            }
            kcpAeadKeyHex = rawAeadKey.trim();
        } else if (rawAeadKeyId > 0) {
            throw new IllegalArgumentException("--kcp-aead-key-id 必须与 --kcp-aead-key 一起用："
                    + "只给 keyId 等于「想加密但没给钥匙」。");
        }
        // 每会话密钥（默认关闭）：它是从 PSK 派生的，所以没有 PSK 就没有派生的根 ——
        // 静默忽略会让「我以为在测每会话密钥」变成一条假前提（数据路径与 PSK 完全相同，
        // 吞吐也一样，只有抓包/日志才能看出用的是哪把钥匙）。
        kcpAeadPerSession = booleanOf(options, "kcp-aead-per-session", false);
        if (kcpAeadPerSession && kcpAead == null) {
            throw new IllegalArgumentException("--kcp-aead-per-session 必须与 --kcp-aead-key 一起用："
                    + "每会话密钥由（PSK, 登录凭证）经 HKDF-SHA256 派生，PSK 是它的根；"
                    + "只给开关等于「想派生但没给根」。");
        }
        // KCP 参数（只对 --transport=kcp 有意义）：不写 = 引擎默认值。
        // 【客户端与服务端必须同源】见 kcpParams 的注释 —— 所以这里解析一次，两处共用。
        kcpParams = parseKcpParameters(options, transport);
        // 在途条数（流水线）：默认 1 = 串行。见 inFlight 的注释。
        inFlight = intOf(options, "in-flight", 1);
        if (inFlight < 1) {
            throw new IllegalArgumentException("--in-flight 必须 >= 1（1 = 串行「发一条等一条」），收到 " + inFlight);
        }
        if (inFlight > 1 && !transport.isReliableOrdered()) {
            throw new IllegalArgumentException("--in-flight 只对 --transport=tcp 或 kcp 有意义："
                    + "本模式用「响应按发送顺序回来」来配对（队列里存的是那条请求的发送时刻），"
                    + "而裸 UDP 会乱序与丢包，这个假设不成立 —— 配上去只会让延迟数字变成随机的。"
                    + "UDP 的「最新优先、丢了就丢」请用 --mode=broadcast --semantics=state 表达。");
        }
        // 多端点（只对 kcp）：每个端点 = 一条 DatagramChannel = 一个 EventLoop 线程，
        // 所以它是"用 N 个线程分担"的唯一配置级手段（见 endpointPorts 的注释）。
        int kcpEndpointCount = intOf(options, "kcp-endpoints", 1);
        if (options.containsKey("kcp-endpoints")) {
            if (transport != TransportKind.KCP) {
                throw new IllegalArgumentException("--kcp-endpoints 只对 --transport=kcp 有意义："
                        + "TCP 是每连接一个 Channel（worker 线程自动分担），裸 UDP 端点没有 KCP 那种"
                        + "「一个 EventLoop 推进所有会话」的结构。静默忽略会让「我以为在测多端点」变成假前提。");
            }
            if (kcpEndpointCount < 1) {
                throw new IllegalArgumentException("--kcp-endpoints 必须 >= 1，收到 " + kcpEndpointCount);
            }
            if (kcpEndpointCount > 1 && lossPercent != null) {
                // 丢包代理是"一个监听端口 → 一个目标端点"；多端点要 N 个代理与 N 套映射，
                // 那会让"这条数字到底经没经代理"变得不可核对。宁可拒绝，也不给一条读不清的数字。
                throw new IllegalArgumentException("--kcp-endpoints>1 暂不支持与 --loss 同时用："
                        + "丢包代理是「一个监听端口 → 一个目标端点」，多端点需要 N 个代理与 N 套端口映射，"
                        + "而那会让「这条数字经没经代理」无法核对。请分开跑：先量多端点的扩容比（不带丢包），"
                        + "再在单端点上量丢包的影响。");
            }
            if (kcpEndpointCount > 1 && location == EngineLocation.EXTERNAL && requestedPort <= 0) {
                throw new IllegalArgumentException("--kcp-endpoints>1 与 --engine=external 一起用时必须给 "
                        + "--port=<第一个端点的端口>：本工具会按 port, port+1, … 假定端点连续，"
                        + "引擎侧要照 engine-config/transport.yaml 配同样数量的端点。");
            }
        }
        // 帧长上限的粗校验：真超了的表现是"引擎直接拒收"（TCP 断连 / UDP 每个数据报都被丢弃），
        // 客户端只看到超时，而报错里不会指出是载荷太大。
        if (payloadBytes + 256 > inByteNumLimit) {
            throw new IllegalArgumentException("--payload=" + payloadBytes
                    + " 太大：帧长会超过引擎的 tcpInByteNumLimit=" + inByteNumLimit
                    + "，引擎会拒收（UDP 上每个数据报都会被丢弃）。请压到 "
                    + (inByteNumLimit - 256) + " 以下，或用 --inByteNumLimit 调大上限。");
        }

        // ---- 帧压缩（默认两侧都关 = base 线；三组对照见 windowbench/docs/04-own-engine-baseline.md）----
        // 客户端上行阈值：0 = 关闭（默认）。开了之后也只看"内层体够大 + 压完更小"，不是每帧都压。
        compressMinBodyBytes = intOf(options, "compress-min-bytes", 0);
        if (compressMinBodyBytes < 0) {
            throw new IllegalArgumentException("--compress-min-bytes 不能为负数（0 = 关闭），收到 "
                    + compressMinBodyBytes + "：它是上行帧的压缩阈值（内层体达到它才考虑压），"
                    + "负数没有含义，要关就写 0。");
        }
        if (mode == LoadMode.BROADCAST && compressMinBodyBytes > 0) {
            throw new IllegalArgumentException("--compress-min-bytes 对 --mode=broadcast 没有可测对象："
                    + "广播模式客户端只收不发（订阅/补帧那两帧不是稳态流量），而服务端推帧是【多收件人】、"
                    + "按设计永不压缩（见 game-platform/engine/docs/07-frame-compression.md）。"
                    + "要量压缩收益请用 --mode=pingpong 或 lane。");
        }
        // 服务端出站压缩：四个键（开关 + 三个参数）。参数给了却没开开关 = "以为调过、实际没压"。
        boolean serverCompressionOption = booleanOf(options, "server-compression", false);
        if (!serverCompressionOption && (options.containsKey("server-compression-level")
                || options.containsKey("server-compression-min-bytes")
                || options.containsKey("server-compression-max-bytes"))) {
            throw new IllegalArgumentException("--server-compression-level / --server-compression-min-bytes / "
                    + "--server-compression-max-bytes 只在 --server-compression=true 时生效："
                    + "给了它们却没开开关，就是「以为调过压缩参数、实际一个端点都没压」。"
                    + "请同时给 --server-compression=true。");
        }
        try {
            serverCompression = new CompressionConfig(serverCompressionOption,
                    intOf(options, "server-compression-level", CompressionConfig.DISABLED.level()),
                    intOf(options, "server-compression-min-bytes", CompressionConfig.DISABLED.minBodyBytes()),
                    intOf(options, "server-compression-max-bytes", CompressionConfig.DISABLED.maxCompressBytes()));
        } catch (IllegalArgumentException e) {
            // 引擎在启动期会再校验一遍（TransportManager 建引擎之前）。这里早失败一次是为了让
            // 报错指向【命令行】而不是"引擎启动失败 + 一堆堆栈"。
            throw new IllegalArgumentException("帧压缩参数非法：" + e.getMessage(), e);
        }
        if (mode == LoadMode.BROADCAST && serverCompression.enabled()) {
            throw new IllegalArgumentException("--server-compression=true 对 --mode=broadcast 不生效："
                    + "服务端推帧是【多收件人】，N 个收件人里只要有一个不支持压缩，整份响应就必须是明文，"
                    + "所以引擎对广播永不压缩（见 game-platform/engine/docs/07-frame-compression.md）。"
                    + "这条组合量不到任何东西，请改用 --mode=pingpong 或 lane。");
        }

        Path moduleDir = locateModuleDir();
        Path resultsRoot = moduleDir.resolve("results");
        try (RunRecorder recorder = RunRecorder.start(mode.runCommand(transportLabel(transport)), resultsRoot,
                redactSecrets(args),
                List.of("被测=com.zyd.game:engine（" + location.description
                                + (location == EngineLocation.EXTERNAL ? "：" + host + ":" + requestedPort : "") + "）",
                        "负载=" + mode.description,
                        "链路=" + transport.description,
                        "传输实现=" + transportImplLabel(),
                        "sweep=" + java.util.Arrays.toString(sweep),
                        "duration=" + durationSec + "s warmup=" + warmupSec + "s"))) {

            Path configDir = recorder.directory().resolve("engine-config");
            Files.createDirectories(configDir);
            int port = location == EngineLocation.EXTERNAL ? requestedPort
                    : (requestedPort > 0 ? requestedPort : freePort(transport));
            // 多端点：in-process 每个端口单独探测（避免撞上别的进程占用的 UDP 端口）；
            // external 按 port, port+1, … 假定连续 —— 引擎侧照 engine-config/transport.yaml 配。
            int[] ports = new int[kcpEndpointCount];
            ports[0] = port;
            for (int i = 1; i < kcpEndpointCount; i++) {
                ports[i] = location == EngineLocation.EXTERNAL ? port + i : freePort(transport);
            }
            endpointPorts = ports;
            // UDP / KCP 模式的可靠通道（登录）端口：进程内由本工具挑，外部由 --claim-port 给。
            claimTcpPort = transport.usesClaim()
                    ? (location == EngineLocation.EXTERNAL ? requestedClaimPort
                            : (requestedClaimPort > 0 ? requestedClaimPort : freePort(TransportKind.TCP)))
                    : -1;
            Path protoDir = writeEngineConfig(configDir, port, claimTcpPort, mode, transport, inByteNumLimit,
                    claimTimeoutMs);
            if (location == EngineLocation.IN_PROCESS) {
                applyEngineSystemProperties(configDir, protoDir, mode);
            }
            if (mode == LoadMode.LANE) {
                // 客户端与服务端共用同一份测试样例：本基准两端同进程，两个池都是进程级单例，
                // 所以这里加载一次，引擎侧读的是同一份文件（路径由系统属性给它）。
                laneCodec = PbCodec.load(protoDir, protoDir.resolve(OwnEngineLaneProtocol.MAPPING_FILE),
                        OwnEngineLaneProtocol.CMD);
                Report.line("泳道夹具已加载：cmd=" + OwnEngineLaneProtocol.CMD
                        + "，请求类=" + laneCodec.requestClass(OwnEngineLaneProtocol.CMD)
                        + "，响应类=" + laneCodec.responseClass(OwnEngineLaneProtocol.CMD));
            }
            if (transport.usesClaim()) {
                if (mode == LoadMode.BROADCAST) {
                    // 广播模式需要【两套】测试样例：认领（可靠通道登录）+ 广播（订阅/推帧/补帧）。
                    // 必须一次加载完：`loadFiles` 会**替换**进程级池，分两次 load 会让先加载的那套
                    // 查不到类（现象是"认领永远 BAD_TOKEN"或"帧解不开"，而两边都不报错）。
                    // 把目录同时当映射路径传：池会递归读目录里的所有 .xml（见 PbCodec.load 的 javadoc）。
                    broadcastCodec = PbCodec.load(protoDir, protoDir,
                            OwnEngineBroadcastProtocol.SUBSCRIBE_CMD);
                    claimCodec = broadcastCodec;
                    Report.line("广播夹具已加载：订阅 cmd=" + OwnEngineBroadcastProtocol.SUBSCRIBE_CMD
                            + "（请求类=" + broadcastCodec.requestClass(OwnEngineBroadcastProtocol.SUBSCRIBE_CMD)
                            + "），推帧 cmd=" + OwnEngineBroadcastProtocol.FRAME_CMD
                            + "（帧类=" + broadcastCodec.responseClass(OwnEngineBroadcastProtocol.FRAME_CMD)
                            + "），补帧 cmd=" + OwnEngineBroadcastProtocol.NACK_CMD
                            + "；认领 cmd=" + OwnEngineClaimProtocol.CMD + " 同一个池");
                } else {
                    // 同上：UDP 模式必须有"测试登录"这条可靠通道的编解码器。
                    claimCodec = PbCodec.load(protoDir, protoDir.resolve(OwnEngineClaimProtocol.MAPPING_FILE),
                            OwnEngineClaimProtocol.CMD);
                    Report.line("认领夹具已加载：cmd=" + OwnEngineClaimProtocol.CMD
                            + "，请求类=" + claimCodec.requestClass(OwnEngineClaimProtocol.CMD)
                            + "，响应类=" + claimCodec.responseClass(OwnEngineClaimProtocol.CMD));
                }
            }
            warnIfHistorySchemaChanged(resultsRoot);

            Report.line("自有引擎基准（" + mode.description + "，链路 " + transport.description + "）");
            Report.line("结果目录：" + recorder.directory().toAbsolutePath());
            Report.line("被测端位置：" + location.id + "（" + location.description + "）"
                    + (location == EngineLocation.EXTERNAL ? "：" + host + ":" + port : ""));
            Report.line("引擎配置：" + configDir.toAbsolutePath() + "（随本次结果一起留底）");
            Report.line("传输实现：" + transportImplLabel()
                    + " —— 【跨环境不可比】Windows 上通常是 NIO、Linux 上是 epoll；"
                    + "同一套代码同一组参数，两者吞吐与延迟不同。要比就比同一种实现下的两组数。");
            Report.line("档位（连接数）：" + java.util.Arrays.toString(sweep)
                    + "，每档预热 " + warmupSec + "s + 测量 " + durationSec + "s × " + repeat + " 次重复，载荷 "
                    + payloadBytes + "B，上行帧长上限 " + inByteNumLimit + "B"
                    + (transport == TransportKind.UDP
                            ? "（UDP 的接收缓冲 = 4 + 它 = " + receiveBufferBytes() + "B）"
                            : transport == TransportKind.KCP
                                    ? "（KCP 的分段上限 = kcp.mtu 默认 1400B；大帧由 KCP 自动分段）"
                                    : ""));
            // 帧压缩必须写进报告：它是"这一轮的字节口径有没有变"的唯一线索。
            // 三组对照（基线 / 只服务端开 / 两端全开）靠的就是这两行 + 留底的 transport.yaml。
            if (compressMinBodyBytes > 0) {
                Report.line("上行帧压缩：开启（--compress-min-bytes=" + compressMinBodyBytes
                        + "）—— 内层体 ≥ 它且压完更小（压缩帧比明文至少省 5 字节头）才压成 103 压缩帧；"
                        + "客户端因此会发 103，服务端对这个会话的响应也会跟着压缩。");
            } else {
                Report.line("上行帧压缩：关闭（--compress-min-bytes 未给 = 0）—— 上行一律明文，"
                        + "线上字节与改造前逐字节一致（这是与历史留底可比的基线口径）。");
            }
            Report.line("服务端出站压缩：" + (serverCompression.enabled()
                    ? "开启（level=" + serverCompression.level() + "，minBodyBytes="
                            + serverCompression.minBodyBytes() + "，maxCompressBytes="
                            + serverCompression.maxCompressBytes() + "）—— 但只压「客户端发过 103」的会话，"
                            + "所以客户端压缩关闭时它【不改变任何字节】"
                    : "关闭（端点未写 compression 段）")
                    + "；写进 " + configDir.resolve("transport.yaml").getFileName() + " 的端点配置。");
            if (mode == LoadMode.BROADCAST) {
                Report.line("广播负载：" + semantics.description + "，服务端 " + frameRateHz
                        + "Hz 推帧，客户端只收不发（订阅 + 补帧除外）。"
                        + "指标是【帧/秒 + 丢帧率 + 单向帧延迟】，与 pingpong/lane 的「往返/秒 + RTT」"
                        + "不是同一口径，不能比较。");
                if (semantics == OwnEngineBroadcastProtocol.Semantics.FRAME) {
                    Report.line("帧同步语义下客户端会为每个缺口发一次 NACK：nacks 与 recovered 的比值"
                            + "就是「补帧这条路真的在跑」的证据；补不上的原因是服务端环形缓冲"
                            + "（= 帧率 × 2 秒，至少 1024 帧）已经绕回覆盖了。");
                } else {
                    Report.line("状态同步语义下客户端不补帧：丢帧直接体现在 lostPercent ——"
                            + "这正是「丢包用新状态覆盖」的代价（丢的是那一帧，不是这一局的正确性）。");
                }
            }
            Report.line("提示：两种模式的数字不可直接混比 —— pingpong 不过泳道，lane 每条请求都过一次"
                    + "（见类注释）。要比「泳道值多少钱」，用同一台机器、同一档位、同一窗口长度各跑一次。");
            if (inFlight > 1) {
                Report.line("在途条数（--in-flight=" + inFlight + "）：每条连接同时保持 " + inFlight
                        + " 条请求在途，响应按发送顺序配对。"
                        + "【这一条改变的是口径】：串行（=1）的吞吐在物理上被钉在 1/RTT 上，"
                        + "所以在途越多吞吐越高是预期的 —— 它量的是「窗口 + 服务端并发」，"
                        + "p99 里同时含「排队时间」。与 --in-flight=1 的数字【不可】直接比吞吐。");
            }
            Report.line("提示：两种链路的数字也不可直接混比 —— TCP 上丢包由内核重传兜住（表现为延迟尖刺），"
                    + "UDP 上丢一个数据报就是一次永久失败。要比「UDP 值多少钱」，同样用同一台机器、"
                    + "同一档位、同一窗口长度各跑一次，并只比吞吐与 RTT（errors 的含义不同，见结论）。");
            if (transport == TransportKind.UDP && payloadBytes > 1400) {
                Report.line("提示：UDP 载荷 " + payloadBytes + "B 超过常见路径 MTU（~1400B）："
                        + "回环上没问题，真机上会被 IP 分片，丢一片整包就废了。");
            }
            if (transport.usesClaim()) {
                Report.line((transport == TransportKind.KCP ? "KCP" : "UDP") + " 模式有【两条通道】：被测链路 "
                        + transport.id + ":" + port
                        + "，可靠通道（测试登录用）TCP:" + claimTcpPort
                        + "。每条连接先经 TCP 登录拿凭证、再在 " + transport.id + " 上认领，"
                        + "然后才开始压 —— 认领是一次性的，对稳态吞吐没有可测影响"
                        + "（它证明的是「生产配置下这条路真的能跑通」）。");
                Report.line("认领窗口（引擎侧 " + transport.id + ".claimTimeoutMS）："
                        + (claimTimeoutMs > 0 ? claimTimeoutMs + "ms（命令行 --claim-timeout-ms）"
                                : "未指定 = 引擎默认 5000ms")
                        + "。它同时是【凭证有效期】与【未认领会话的回收超时】："
                        + "弱网/高丢包下重试预算（3 轮 × 3 次 × --timeout=" + timeoutMs
                        + "ms）很容易超过它，超了就是 EXPIRED（客户端必须重新登录，不能重放同一张票）。");
            }
            if (transport == TransportKind.KCP) {
                Report.line("KCP 参数：mtu=" + kcpParams.mtu() + "，nodelay=" + kcpParams.nodelay()
                        + "，interval=" + kcpParams.interval() + "ms，fastResend=" + kcpParams.fastResend()
                        + "（客户端与服务端【同源】：工具解析一次，两处共用；"
                        + "mtu 同时是引擎的接收缓冲上限）");
                if (endpointPorts.length > 1) {
                    // 多端点 = 多个 EventLoop 线程。这是"单端点上限 ≈ 一个线程"的唯一配置级解法，
                    // 所以必须把分配方式写进报告（读的人要知道第 i 条连接连的是哪个端口）。
                    Report.line("KCP 多端点：" + endpointPorts.length + " 个端点（"
                            + java.util.Arrays.toString(endpointPorts) + "），每条端点 = 一条 DatagramChannel = "
                            + "一个独立 EventLoop 线程；客户端按 connIndex % " + endpointPorts.length
                            + " 分散（确定性分配，同一份参数跑两遍第 i 条连接连的端口一样）。"
                            + "判据：若吞吐随端点数近似线性上升，说明瓶颈确实是「一个线程」而不是「一个协议」。");
                }
                Report.line("KCP 加密：" + (kcpAead == null
                        ? "明文（未给 --kcp-aead-key）"
                        : "AEAD/AES-256-GCM（keyId=" + kcpAead.keyId()
                                + "，每个数据报多 " + KcpAead.OVERHEAD + " 字节）"
                                + (kcpAeadPerSession
                                        ? "；【每会话密钥】PSK 只作 HKDF 的根，业务数据报用（PSK, 登录凭证）派生的那把"
                                        : "；全局 PSK（所有会话共用一把）")));
            }
            if (repeat == 1) {
                Report.line("提示：--repeat=1 时看不出离散度，而「这次和上次差多少」正是判断"
                        + "「某个改动有没有效果」的分辨率下限 —— 做基线建议 --repeat=3。");
            }
            Report.blank();

            // 丢包代理（--loss）：客户端连代理端口，代理再转发到引擎端口。
            // 注意它必须在【引擎起来之后】建 —— 它要拿到引擎真实绑定的端口。
            UdpLossProxy proxy = null;
            int drivePort = port;
            if (lossPercent != null) {
                proxy = UdpLossProxy.start(0, new InetSocketAddress(host, port), lossPercent, LOSS_SEED);
                drivePort = proxy.port();
                // 经代理时客户端只连代理那一个端口（多端点与 --loss 互斥，参数校验已挡掉）。
                endpointPorts = new int[]{drivePort};
                Report.line("丢包代理已启动：客户端 → 127.0.0.1:" + drivePort + " → 引擎 " + host + ":" + port
                        + "（丢包率 " + lossPercent + "%）");
                if (lossPercent == 0) {
                    Report.line("提示：--loss=0 是【代理开销】的对照组 —— 它量的是「多一跳」的代价，"
                            + "与直连档的差异就是代理本身的开销；丢包的影响 = 本档与 0% 档的差异。");
                } else {
                    Report.line("提示：本轮的数字【不能】与直连档直接比 —— 它多了一跳（代理）。"
                            + "要比丢包的影响，先跑一轮 --loss=0 拿到「经代理但不丢包」的对照。");
                }
                Report.blank();
            }

            GameServerEngine engine = null;
            if (location == EngineLocation.IN_PROCESS) {
                engine = new GameServerEngine();
                if (serverCompression.enabled()) {
                    // 必须在 start() 之前注册（引擎启动后才会收到帧，晚一步就漏掉前面的）。
                    // 只在服务端压缩打开时注册：base 线（两侧全关）连一次原子自增都不该多。
                    engine.setMetrics(new CompressionProbeMetrics());
                    Report.line("服务端压缩指标已注册：将输出 onCompressedFrame(ok/fail)、明文 CmdPb 数、"
                            + "出站字节数 —— 它们就是灰度判据（b 组 ok 必须为 0，c 组 ok 上涨且 fail=0）");
                }
                engine.start();
                if (!engine.isRunning()) {
                    // 启动失败必须显式统一处理：否则后面的数字全是 0，看起来像"服务器扛不住"。
                    Report.line("[FAIL] 引擎启动失败（见上方日志）；本次不产出任何数字。");
                    recorder.writeConclusion("引擎启动失败，本次运行不构成基准结论。",
                            List.of("先看 report.txt 里 <GameServerEngine> server start error. 的堆栈"));
                    throw new PreconditionFailure("引擎启动失败（见 report.txt）");
                }
                Report.line("引擎已启动：port=" + port
                        + (endpointPorts.length > 1 ? "（多端点：" + java.util.Arrays.toString(endpointPorts) + "）" : "")
                        + "，isRunning=" + engine.isRunning());
            } else {
                printExternalEngineInstructions(configDir, protoDir, host, port, mode, transport);
                // UDP / KCP 无法在"发第一个数据报之前"探测可达性（没有握手）：跳过这项检查，
                // 由第一个窗口的 errors/note 回答可达性 —— 并在报告里写明这件事。
                boolean reachable = transport.isDatagram() || canConnect(host, port, timeoutMs);
                if (!reachable) {
                    // 与"启动失败"同样的收尾：连不上时跑完一轮只会得到一堆失败，
                    // 而"errors>0 的吞吐不能当承载量"这条判据要求先排除掉前提问题。
                    Report.line("[FAIL] 连不上外部引擎 " + host + ":" + port + "；本次不产出任何数字。");
                    recorder.writeConclusion("外部引擎不可达，本次运行不构成基准结论。",
                            List.of("确认引擎进程在跑，且 --host/--port 与它【实际】绑的端口一致"
                                            + "（配置里写 0 时只有引擎自己知道绑到哪，见 engine-demo 的 RunEngine 输出）",
                                    "引擎侧配置模板见 engine-config/（本次已写出）"));
                    throw new PreconditionFailure("连不上外部引擎 " + host + ":" + port);
                }
                if (transport.isDatagram()) {
                    Report.line("注意：" + transport.id + " 没有握手，本工具无法在压测前探测可达性 —— "
                            + "若端口/地址不对，第一个窗口会表现为「全部超时」（见 windows.tsv 的 note 列）。");
                }
            }
            Report.blank();

            List<String> notes = new ArrayList<>();
            try {
                for (int conns : sweep) {
                    if (mode == LoadMode.BROADCAST) {
                        notes.add(runBroadcastLevel(engine, location, transport, host, drivePort, conns, warmupSec,
                                durationSec, repeat, payloadBytes, timeoutMs, frameRateHz, semantics,
                                recorder));
                    } else {
                        notes.add(runLevel(engine, location, host, mode, transport, drivePort, conns,
                                warmupSec, durationSec, repeat, payloadBytes, timeoutMs, recorder));
                    }
                }
                if (proxy != null) {
                    notes.add("丢包代理：配置 " + lossPercent + "% → 实测 "
                            + format(proxy.measuredLossPercent()) + "%（转发 "
                            + (proxy.forwardedToTarget() + proxy.forwardedToClient()) + " 个、丢弃 "
                            + (proxy.droppedToTarget() + proxy.droppedToClient()) + " 个，客户端通道 "
                            + proxy.clientLinks() + " 条）");
                }
                // 【压缩真的发生了吗】"失败=0"证明不了通路通：压缩判据可以一次都没触发，
                // 那会是一份看起来完全正常的明文留底，而报告上写着"两端全开"。
                // 所以开关打开时必须给出压缩帧占比（全轮累计，含预热窗口）。
                if (compressMinBodyBytes > 0 || serverCompression.enabled()) {
                    StringBuilder compressNote = new StringBuilder();
                    compressNote.append("帧压缩实测（全轮累计）：上行 ")
                            .append(uplinkCompressedFrames.get()).append("/").append(uplinkFrames.get())
                            .append(" 帧被压成 103（")
                            .append(percentOf(uplinkCompressedFrames.get(), uplinkFrames.get()))
                            .append("），下行 ").append(downlinkCompressedFrames.get()).append("/")
                            .append(downlinkFrames.get()).append(" 帧是 103（")
                            .append(percentOf(downlinkCompressedFrames.get(), downlinkFrames.get()))
                            .append("）");
                    if (compressMinBodyBytes > 0 && uplinkFrames.get() > 0 && uplinkCompressedFrames.get() == 0) {
                        compressNote.append("。上行 0% = 客户端一帧都没压："
                                + "要么体小于 --compress-min-bytes=").append(compressMinBodyBytes)
                                .append("，要么压完更大（判据是 compressed+5 < inner）");
                    }
                    if (serverCompression.enabled() && downlinkFrames.get() > 0
                            && downlinkCompressedFrames.get() == 0) {
                        // 这一句必须给出"为什么"，否则 0% 会被读成"响应跟随请求没生效"。
                        // 两种模式的响应体都只有几十字节（心跳回 {"serverTimestamp":..}、泳道回 value），
                        // 低于服务端 minBodyBytes 时判据本来就不该触发 —— 那是正确行为，不是故障。
                        compressNote.append("。下行 0% 的原因：本轮响应体最大 ")
                                .append(downlinkMaxBodyBytes.get())
                                .append(" 字节，服务端阈值 minBodyBytes=")
                                .append(serverCompression.minBodyBytes())
                                .append("（小于它不压，且压缩外层多 5 字节）—— 这属于判据本身不触发，"
                                        + "不是「响应跟随请求」失效；要验下行压缩，需让响应体超过该阈值"
                                        + "（下行压缩本身由 engine 的 CmdPbEndToEndRoundTripTest 覆盖）");
                    }
                    if (serverCompression.enabled() && location == EngineLocation.IN_PROCESS) {
                        // 服务端自己看到的数字：这是 b 组（ok 必须 0）与 c 组（ok 上涨、fail 恒 0）
                        // 的判据来源。fail 非 0 = 对端实现与协议不符，不是"压缩没用"。
                        compressNote.append("。服务端指标（EngineMetrics 探针）：压缩帧 ok=")
                                .append(serverCompressedFramesOk.get()).append(" / fail=")
                                .append(serverCompressedFramesRejected.get())
                                .append("，明文 CmdPb=").append(serverCleartextCmdPb.get())
                                .append("，出站字节=").append(serverOutboundBytes.get())
                                .append("（压缩生效时是压缩后的值）—— b 组（客户端不发 103）要求 ok=0，"
                                        + "c 组要求 ok>0 且 fail=0");
                    }
                    notes.add(compressNote.toString());
                }
            } finally {
                Report.blank();
                if (engine != null) {
                    Report.line("关闭引擎并等待终止…");
                    engine.shutdown();
                    boolean terminated = engine.awaitServerShutdown(30, TimeUnit.SECONDS);
                    Report.line("引擎已终止：" + terminated);
                } else {
                    Report.line("外部引擎不在本进程内，本工具不关闭它（请自行停止引擎侧进程）。");
                }
                if (proxy != null) {
                    Report.line("关闭丢包代理…（实测丢包率 " + format(proxy.measuredLossPercent()) + "%）");
                    proxy.close();
                }
            }

            recorder.recordText("读这份报告时必须知道的三件事", String.join("\n",
                    "1) 本次负载是「" + mode.description + "」、链路是「" + transport.description + "」；"
                            + "两种模式跑的是同一条传输链路，差别在处理器那一层"
                            + "（pingpong 不过泳道，lane 每条请求都过一次）。",
                    "2) 载荷不是真 protobuf（心跳是 JSON，admin 是手写二进制）、载体是 "
                            + transport.description + "：不含 WebSocket 组帧"
                            + (transport == TransportKind.UDP
                                    ? "；一个数据报恰好装一条完整帧（与引擎侧约定一致）"
                                    : transport == TransportKind.KCP
                                            ? "；一条 KCP 消息恰好装一条完整帧（大帧由 KCP 自动分段）"
                                            : "。"),
                    "3) " + (location == EngineLocation.EXTERNAL
                            ? "被测引擎在【进程外】（" + host + ":" + port + "）：本工具只施压，"
                                    + "引擎侧配置由启动它的一方决定（模板见 engine-config/）；"
                                    + "sessions/closed 记 -1、泳道读数标「不可得」都是因为这个。"
                            : "数字是同一台机器上压测端与被测端同进程的结果：压测线程与被测线程抢同一批 CPU，")
                            + System.lineSeparator()
                            + "   所以它给的是「这台机器上引擎这一层的量级」，不是「生产容量」。"
                            + "跨机器比较前先固定这两端。"));
            recorder.writeConclusion(conclusion(mode, location, transport, notes), List.of(
                    "被测：com.zyd.game:engine（" + location.description
                            + (location == EngineLocation.EXTERNAL ? "：" + host + ":" + port : "")
                            + "，" + transport.description + " + " + mode.description + "）",
                    location == EngineLocation.EXTERNAL
                            ? "压测端与被测端【不共享 JVM】（引擎在另一个进程里）；是否同机取决于 --host"
                            : "压测端与被测端同进程、同机器（共享 CPU）",
                    "机器与 JVM 见 meta.txt；结果只与「同配置同机器」的其它运行可比",
                    "不含：protobuf 编解码、WebSocket、业务逻辑与下游（DB/Redis/RMI）",
                    transport == TransportKind.UDP
                            ? "UDP 的 errors 是【丢包计数】（超时后继续压）；TCP/KCP 的 errors 是【故障计数】"
                                    + "（一次失败即结束该连接的窗口）—— 两者的 errors 不可直接对比，"
                                    + "要比就比吞吐与 RTT"
                            : transport == TransportKind.KCP
                                    ? "KCP 的 errors 是【故障计数】：KCP 会重传，等不到响应就是真故障"
                                            + "（一次失败即结束该连接的窗口）"
                                    : "TCP 的 errors 是【故障计数】：一次超时/断连即结束该连接的窗口",
                    location == EngineLocation.EXTERNAL
                            ? "外部引擎：sessions/closed 记 -1、泳道读数不可得（本工具读不到引擎内部计数）"
                            : "引擎内部计数（会话数 / actor 额度）由本进程直接读取",
                    mode == LoadMode.PINGPONG
                            ? "本模式不含 actor 泳道（心跳处理器有意不过 SessionRequestLane）"
                            : "本模式的负载是 CmdPb 扩展往返（cmd " + OwnEngineLaneProtocol.CMD
                                    + "），含一次完整的泳道投递"));
            Report.blank();
            Report.line("留底完成：" + recorder.directory().toAbsolutePath());
        }
    }

    /**
     * 跑一个广播档位：预热一次，然后做 {@code repeat} 次测量窗口。
     *
     * <p>
     * 与 {@link #runLevel} 的差别不只是"指标不同"，而是<b>数字的读法不同</b>：
     * 这里的吞吐由服务端的帧率决定（理论上限 = {@code 帧率 × 连接数}），
     * 所以"帧/秒"本身说明不了容量 —— 要看的是<b>丢帧率</b>与<b>帧延迟</b>随连接数的变化，
     * 以及帧同步语义下<b>补帧的代价</b>。
     */
    private static String runBroadcastLevel(GameServerEngine engine, EngineLocation location,
                                            TransportKind transport, String host,
                                            int port, int conns, int warmupSec, int durationSec, int repeat,
                                            int payloadBytes, int timeoutMs, int frameRateHz,
                                            OwnEngineBroadcastProtocol.Semantics semantics,
                                            RunRecorder recorder) throws InterruptedException {
        if (warmupSec > 0) {
            Report.line("预热 " + conns + " 连接 × " + warmupSec + "s …");
            driveBroadcast(transport, host, port, conns, warmupSec, payloadBytes, timeoutMs, frameRateHz, semantics,
                    null, null);
        }
        List<Double> rates = new ArrayList<>();
        List<Long> p50s = new ArrayList<>();
        List<Long> p99s = new ArrayList<>();
        List<Double> lostPercents = new ArrayList<>();
        long totalFrames = 0;
        long totalLost = 0;
        long totalNacks = 0;
        long totalRecovered = 0;
        String firstFailure = null;
        for (int r = 1; r <= repeat; r++) {
            Report.line("测量 " + conns + " 连接 × " + durationSec + "s（第 " + r + "/" + repeat + " 次，"
                    + semantics.description + "，" + frameRateHz + "Hz）…");
            LatencyHistogram latency = new LatencyHistogram();
            BroadcastCounters counters = new BroadcastCounters();
            driveBroadcast(transport, host, port, conns, durationSec, payloadBytes, timeoutMs, frameRateHz, semantics,
                    latency, counters);

            double seconds = counters.averageWindowSeconds();
            long frames = counters.frames.get();
            long lost = counters.lost.get();
            double perSec = seconds > 0 ? frames / seconds : 0.0;
            // 丢帧率的分母是"本该收到多少帧"：收到的 + 丢的。用"帧率 × 连接数 × 秒"当分母也可以，
            // 但那会把"服务端少发了"也算成丢帧（那是另一类故障，靠 stalls 与帧率本身发现）。
            long expectedTotal = frames + lost;
            double lostPercent = expectedTotal == 0 ? 0.0 : lost * 100.0 / expectedTotal;
            int sessions = engine == null ? -1 : engine.getTransportManager().getRegisteredSessionCount();
            int closed = engine == null ? -1 : engine.getTransportManager().getCloseSessionCount();
            LaneStats lane = laneStats(location);
            String failure = counters.firstFailure.get();
            String note = failure == null ? (lost == 0 ? "clean" : "lost=" + lost) : sanitize(failure);
            recorder.recordRow("broadcast", BROADCAST_HEADER, String.join("\t",
                    String.valueOf(conns), LoadMode.BROADCAST.id, semantics.id, transportLabel(transport),
                    String.valueOf(r),
                    String.valueOf(frameRateHz), String.valueOf(frames), format(perSec),
                    String.valueOf(lost), format(lostPercent), String.valueOf(counters.nacks.get()),
                    String.valueOf(counters.recovered.get()),
                    String.valueOf(latency.percentileMicros(0.50)),
                    String.valueOf(latency.percentileMicros(0.90)),
                    String.valueOf(latency.percentileMicros(0.99)), String.valueOf(latency.maxMicros()),
                    String.valueOf(counters.stalls.get()), note));
            Report.line(String.format(Locale.ROOT,
                    "    %.0f 帧/秒（%d 帧，%.1fs），丢帧 %d（%.2f%%），补帧请求 %d / 已恢复 %d，"
                            + "帧延迟 p50=%dus p90=%dus p99=%dus max=%dus，卡顿 %d",
                    perSec, frames, seconds, lost, lostPercent, counters.nacks.get(),
                    counters.recovered.get(), latency.percentileMicros(0.50),
                    latency.percentileMicros(0.90), latency.percentileMicros(0.99),
                    latency.maxMicros(), counters.stalls.get()));
            Report.line("    " + lane.summary());
            if (failure != null) {
                Report.line("    首例失败原因：" + sanitize(failure));
                if (firstFailure == null) {
                    firstFailure = sanitize(failure);
                }
            }
            rates.add(perSec);
            p50s.add(latency.percentileMicros(0.50));
            p99s.add(latency.percentileMicros(0.99));
            lostPercents.add(lostPercent);
            totalFrames += frames;
            totalLost += lost;
            totalNacks += counters.nacks.get();
            totalRecovered += counters.recovered.get();
        }

        java.util.Collections.sort(rates);
        java.util.Collections.sort(p50s);
        java.util.Collections.sort(p99s);
        java.util.Collections.sort(lostPercents);
        double min = rates.get(0);
        double max = rates.get(rates.size() - 1);
        double median = rates.get(rates.size() / 2);
        double spread = min > 0 ? (max - min) / min * 100.0 : 0.0;
        double medianLost = lostPercents.get(lostPercents.size() / 2);
        String summary = String.format(Locale.ROOT,
                "conns=%d → 帧率中位 %.0f 帧/秒（极差 %.0f~%.0f，%.1f%%），丢帧中位 %.2f%%，"
                        + "p50 %d~%dus，p99 %d~%dus，补帧 %d / 恢复 %d",
                conns, median, min, max, spread, medianLost, p50s.get(0), p50s.get(p50s.size() - 1),
                p99s.get(0), p99s.get(p99s.size() - 1), totalNacks, totalRecovered);
        Report.line("  " + summary);
        Map<String, String> step = new LinkedHashMap<>();
        step.put("mode", LoadMode.BROADCAST.id);
        step.put("semantics", semantics.id);
        step.put("frameRateHz", String.valueOf(frameRateHz));
        step.put("repeat", String.valueOf(repeat));
        step.put("frames", String.valueOf(totalFrames));
        step.put("lostFrames", String.valueOf(totalLost));
        step.put("nacks", String.valueOf(totalNacks));
        step.put("recovered", String.valueOf(totalRecovered));
        step.put("spreadPercent", format(spread));
        if (firstFailure != null) {
            step.put("firstFailure", firstFailure);
        }
        recorder.recordStep("level", "conns=" + conns, summary, step);
        return summary;
    }

    /**
     * 跑一个连接档位：预热一次，然后做 {@code repeat} 次测量窗口。
     *
     * <p>
     * <b>为什么要重复</b>：同机压测的离散度就是这台机器能分辨的最小差异 ——
     * 实测两次同负载同档位相差 8%~13%（JIT/GC/调度）。只跑一次时，
     * "改了参数快了 5%" 与"这次运气好"分不开。所以重复的结果逐条进
     * {@code windows.tsv}（带 {@code repeat} 列），并在控制台与结论里给出
     * 中位数与极差，让"差异是否大于离散度"可以被直接判断。
     *
     * @return 一行可读摘要（进控制台与 steps）
     */
    private static String runLevel(GameServerEngine engine, EngineLocation location, String host,
                                   LoadMode mode, TransportKind transport, int port, int conns,
                                   int warmupSec, int durationSec,
                                   int repeat, int payloadBytes, int timeoutMs, RunRecorder recorder)
            throws InterruptedException {
        if (warmupSec > 0) {
            Report.line("预热 " + conns + " 连接 × " + warmupSec + "s …");
            drive(mode, transport, host, port, conns, warmupSec, payloadBytes, timeoutMs, inFlight, null, null);
        }
        List<Double> throughputs = new ArrayList<>();
        List<Long> p50s = new ArrayList<>();
        List<Long> p99s = new ArrayList<>();
        long totalTrips = 0;
        long totalErrors = 0;
        String firstFailure = null;
        // 认领的成败单独统计（每轮窗口重新建连接 → 重新认领）。理由：认领失败会让
        // "那条连接一个请求都没发"，它与"链路丢了包"在 errors 里长得一样，
        // 而两者的处置完全不同（调 claimTimeoutMS / 换链路 vs 查容量）。
        int claimsOkBefore = claimsOk.get();
        int claimsFailedBefore = claimsFailed.get();
        int expiredBefore = claimsExpired.get();
        int roundsBefore = claimRoundsUsed.get();
        int framesBefore = claimFramesSent.get();
        // 窗口外耗时（建连 + 认领，含重试）—— 多轮重复取最大值：它衡量的是"准备动作最贵的那一轮"。
        long setupMillis = 0;
        for (int r = 1; r <= repeat; r++) {
            Report.line("测量 " + conns + " 连接 × " + durationSec + "s（第 " + r + "/" + repeat + " 次）…");
            LatencyHistogram rtt = new LatencyHistogram();
            AtomicLong roundTrips = new AtomicLong();
            AtomicLong errors = new AtomicLong();
            AtomicReference<String> failure = new AtomicReference<>();
            long startedNanos = System.nanoTime();
            drive(mode, transport, host, port, conns, durationSec, payloadBytes, timeoutMs, inFlight, rtt,
                    new Counters(roundTrips, errors, failure));
            long elapsedNanos = System.nanoTime() - startedNanos;

            // 分母用【配置的测量时长】而不是墙钟（2026-10-20 改）。每线程都在"自己准备好之后"
            // 跑满 durationSec（见 drive 里 deadlineNanos 的位置），所以 trips 对应的负载时长就是它。
            // 墙钟还包含建连 + 认领：UDP/KCP 在丢包链路上认领要重试（每次最多等 --timeout），
            // 把它算进分母会按"准备动作耗时"给吞吐打折 —— 实测 20% 丢包 + 3s 窗口时
            // 整条窗口被认领吃光，读数变成「0 往返/秒、失败=0」（看起来像服务端不干活）。
            double seconds = durationSec;
            long trips = roundTrips.get();
            double throughput = trips / seconds;
            long setupMillisThisWindow = Math.max(0,
                    (elapsedNanos - TimeUnit.SECONDS.toNanos(durationSec)) / 1_000_000);
            setupMillis = Math.max(setupMillis, setupMillisThisWindow);
            // 引擎在别的进程里时这两列<b>不可得</b>：写 -1 而不是 0 ——
            // 0 会被读成"一个会话都没有"（假结论），-1 只可能是"没采集"（口径写在报告里）。
            int sessions = engine == null ? -1 : engine.getTransportManager().getRegisteredSessionCount();
            int closed = engine == null ? -1 : engine.getTransportManager().getCloseSessionCount();
            LaneStats lane = laneStats(location);
            String note = errors.get() == 0 ? "clean"
                    : "errors=" + errors.get() + " first=" + sanitize(failure.get());
            if (inFlight > 1) {
                // 口径必须跟着行走进留底：in-flight>1 的吞吐与 =1 不可直接比（后者被 1/RTT 钉住），
                // 而 windows.tsv 会被跨运行汇总，读的人只能靠这一列分辨。
                note = "in-flight=" + inFlight + " " + note;
            }
            recorder.recordRow("windows", WINDOW_HEADER, String.join("\t",
                    String.valueOf(conns), mode.id, transportLabel(transport), String.valueOf(r), String.valueOf(trips),
                    format(throughput),
                    String.valueOf(rtt.percentileMicros(0.50)), String.valueOf(rtt.percentileMicros(0.90)),
                    String.valueOf(rtt.percentileMicros(0.99)), String.valueOf(rtt.maxMicros()),
                    String.valueOf(errors.get()), String.valueOf(sessions), String.valueOf(closed),
                    String.valueOf(lane.rejectedSubmissions()), String.valueOf(lane.deniedAcquires()),
                    note));
            Report.line(String.format(Locale.ROOT,
                    "    %.0f 次往返/秒，RTT p50=%dus p90=%dus p99=%dus max=%dus，失败=%d",
                    throughput, rtt.percentileMicros(0.50), rtt.percentileMicros(0.90),
                    rtt.percentileMicros(0.99), rtt.maxMicros(), errors.get()));
            // 泳道读数与吞吐同屏：它回答的是"这条链路是不是被额度/背压钉住了"，
            // 只看吞吐曲线分不出"到了平台期"和"被额度挡回去"。
            Report.line("    " + lane.summary());
            if (errors.get() > 0) {
                Report.line("    首例失败原因：" + sanitize(failure.get()));
                if (firstFailure == null) {
                    firstFailure = sanitize(failure.get());
                }
            }
            throughputs.add(throughput);
            p50s.add(rtt.percentileMicros(0.50));
            p99s.add(rtt.percentileMicros(0.99));
            totalTrips += trips;
            totalErrors += errors.get();
        }

        java.util.Collections.sort(throughputs);
        java.util.Collections.sort(p50s);
        java.util.Collections.sort(p99s);
        double min = throughputs.get(0);
        double max = throughputs.get(throughputs.size() - 1);
        double median = throughputs.get(throughputs.size() / 2);
        double spread = min > 0 ? (max - min) / min * 100.0 : 0.0;
        String summary = String.format(Locale.ROOT,
                "conns=%d → 吞吐中位 %.0f 次往返/秒（极差 %.0f~%.0f，%.1f%%），p50 %d~%dus，p99 %d~%dus，失败=%d",
                conns, median, min, max, spread, p50s.get(0), p50s.get(p50s.size() - 1),
                p99s.get(0), p99s.get(p99s.size() - 1), totalErrors);
        Report.line("  " + summary);
        int claimsOkThis = claimsOk.get() - claimsOkBefore;
        int claimsFailedThis = claimsFailed.get() - claimsFailedBefore;
        int expiredThis = claimsExpired.get() - expiredBefore;
        int roundsThis = claimRoundsUsed.get() - roundsBefore;
        int framesThis = claimFramesSent.get() - framesBefore;
        Map<String, String> step = new LinkedHashMap<>();
        step.put("mode", mode.id);
        step.put("repeat", String.valueOf(repeat));
        step.put("roundTrips", String.valueOf(totalTrips));
        step.put("errors", String.valueOf(totalErrors));
        step.put("spreadPercent", format(spread));
        if (transport.usesClaim()) {
            // 只有 UDP/KCP 有认领。写进 steps.tsv 是为了让"认领失败率"能被机器读 ——
            // 调 claimTimeoutMS 时它就是因变量（report.txt 里同时有一行给人看的）。
            // 【窗口外耗时】= 墙钟 − 配置时长 = 建连 + 认领（含重试）的代价：它是"认领窗口够不够"
            // 的直接观测量（窗口太紧时会出现额外的重新登录轮次，这个数就变大）。
            Report.line(String.format(Locale.ROOT, "  认领：成功 %d / 失败 %d；EXPIRED %d 次；平均 %.2f 轮 / %.2f 帧；"
                            + "窗口外耗时 %dms（建连 + 认领，含重试；失败的那条连接一个请求都没发，"
                            + "会被算进上一行的「失败」）",
                    claimsOkThis, claimsFailedThis, expiredThis,
                    claimsOkThis == 0 ? 0.0 : (double) roundsThis / claimsOkThis,
                    claimsOkThis == 0 ? 0.0 : (double) framesThis / claimsOkThis,
                    setupMillis));
            step.put("claimsOk", String.valueOf(claimsOkThis));
            step.put("claimsFailed", String.valueOf(claimsFailedThis));
            step.put("claimsExpired", String.valueOf(expiredThis));
            step.put("claimRounds", String.valueOf(roundsThis));
            step.put("claimFrames", String.valueOf(framesThis));
            step.put("setupMillis", String.valueOf(setupMillis));
            if (setupMillis * 4 > durationSec * 1000L) {
                Report.line("    ⚠ 准备动作占了窗口的 " + (setupMillis * 100 / Math.max(1, durationSec * 1000L))
                        + "%：吞吐分母用的是配置时长（不含准备动作），但「这条连接真正在压的时间」比配置的短。"
                        + "丢包链路上这是正常的重试代价；要看清链路容量请把 --duration 调大，或调大 claimTimeoutMS。");
            }
        }
        if (firstFailure != null) {
            step.put("firstFailure", firstFailure);
        }
        recorder.recordStep("level", "conns=" + conns, summary, step);
        return summary;
    }

    /**
     * 可变的计数器（预热阶段传 {@code null} 表示"结果丢弃"）。
     * <p>
     * {@code firstFailure} 只保留第一条失败原因（{@code compareAndSet} 抢写）：
     * 失败时的第一条原因通常就是根因，后面几千条只是它的重复；
     * 而把它丢掉会让"服务端没回"与"回错了东西"在留底里变成同一个数字。
     */
    private record Counters(AtomicLong roundTrips, AtomicLong errors, AtomicReference<String> firstFailure) {
    }

    /**
     * 泳道（{@code ms_session} 模块）与 actor 背压的读数。
     *
     * @param rejectedSubmissions 因邮箱满被拒绝的提交数（累计）；&gt;0 说明确实在丢请求
     * @param deniedAcquires      拿不到模块额度被挡回去的次数（累计）；&gt;0 说明额度不够
     * @param registered          该模块是否已登记（未登记时其余字段无意义）
     * @param permit              生效的模块额度；未登记时为 -1
     * @param permitSource        cap 来源（{@code code(<constructor>)} / {@code config(<Type>)}）
     * @param peakInFlight        本区间内该模块用到的最高在管数（额度该配多大的直接依据）
     */
    private record LaneStats(long rejectedSubmissions, long deniedAcquires, boolean registered,
                             int permit, String permitSource, int peakInFlight, boolean external) {

        String summary() {
            if (external) {
                // 外部引擎：本进程的 actor 运行时是空的，"没采集"与"没发生"在数字上都是 0，
                // 所以这里必须说"不可得"，而不是打一串 0 让人读成"额度没拦过"。
                return "泳道读数：不可得（引擎在进程外，" + SessionRequestLane.MODULE
                        + " 的额度/背压只能由引擎侧观测）";
            }
            if (!registered) {
                return "泳道读数：模块 " + SessionRequestLane.MODULE + " 未登记（本模式未用过泳道？）";
            }
            return String.format(Locale.ROOT,
                    "泳道读数：%s 额度=%d(%s) peak=%d denied=%d；actor 拒绝提交=%d",
                    SessionRequestLane.MODULE, permit, permitSource, peakInFlight, deniedAcquires,
                    rejectedSubmissions);
        }
    }

    private static LaneStats laneStats(EngineLocation location) {
        if (location == EngineLocation.EXTERNAL) {
            return new LaneStats(0, 0, false, -1, "n/a", 0, true);
        }
        long rejected = 0;
        for (ActorRuntimeStats stats : ActorRuntimeMonitor.snapshot()) {
            rejected += stats.rejectedSubmissions();
        }
        TypePermitStats permit = ActorRuntimeMonitor.modulePermitSnapshot(SessionRequestLane.MODULE);
        if (permit == null) {
            return new LaneStats(rejected, 0, false, -1, "n/a", 0, false);
        }
        return new LaneStats(rejected, permit.deniedAcquires(), true, permit.maxConcurrentTasks(),
                permit.permitSource(), permit.peakInFlight(), false);
    }

    /**
     * 打印"引擎侧要怎么起"——外部模式的前提必须写在报告里，否则这份数字会被当成
     * "同样配置下的结论"（实际引擎侧配置由别人决定）。
     * <p>
     * 配置模板仍然由本工具写进 {@code engine-config/}（随结果留底），所以这一段是<b>可照抄的</b>：
     * 把该目录拷到引擎那台机器，按这几行 {@code -D} 起 {@code RunEngine} 即可。
     */
    private static void printExternalEngineInstructions(Path configDir, Path protoDir, String host,
                                                      int port, LoadMode mode, TransportKind transport) {
        Report.line("引擎在【进程外】：" + host + ":" + port + " —— 本工具不启动、不关闭、不写它的运行期配置。");
        Report.line("引擎侧请照这份前提起（配置模板已随本次结果写到 engine-config/）：");
        Report.line("  -D" + SystemPropertyKeys.CONFIG_PATH + "=" + configDir.toAbsolutePath());
        Report.line("  -D" + SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH + "=" + protoDir.toAbsolutePath());
        Report.line("  -D" + SystemPropertyKeys.PROTO_MAPPING_PATH + "=" + protoDir.toAbsolutePath());
        Report.line("  入口：com.zyd.game.engine.demo.RunEngine（engine-demo 模块；只起引擎、不压测）");
        Report.line("  端口：引擎必须绑在 " + port + "（配置里写 0 时它自己挑，那时以它的 READY 行为准）");
        if (transport.usesClaim()) {
            Report.line("  ⚠ " + (transport == TransportKind.KCP ? "KCP" : "UDP")
                    + "：引擎侧必须按 transport.yaml 配【两个端点】—— 被测的 " + transport.id + " 端点"
                    + "（port=" + port + "）与可靠通道 TCP 端点（port=" + claimTcpPort + "）；"
                    + "本工具用 --claim-port=" + claimTcpPort + " 去那条 TCP 通道做测试登录。"
                    + "模板已写出，见 engine-config/transport.yaml。"
                    + "注意 " + transport.id + " 【无法在发第一个数据报之前探测可达性】—— 连错端口只会表现为"
                    + "超时与 errors，所以先看第一个窗口的 note 列。");
        }
        if (mode == LoadMode.LANE || transport.usesClaim()) {
            Report.line("  ⚠ 引擎侧 classpath 还必须包含本模块的 test-classes："
                    + "回包的扩展 " + OwnEngineLaneExtension.class.getName()
                    + "（泳道）与 " + OwnEngineClaimExtension.class.getName()
                    + "（UDP/KCP 的测试登录）在那里。");
        }
        if (mode == LoadMode.BROADCAST) {
            Report.line("  ⚠ 广播：引擎侧 classpath 还必须包含本模块的 test-classes —— 推帧的扩展 "
                    + OwnEngineBroadcastExtension.class.getName()
                    + " 在那里（engine-config/extension.yaml 已按类名点名它）。"
                    + "帧率与载荷由客户端在订阅请求里声明、服务端回显生效值，所以引擎侧"
                    + "【不需要】额外配帧率；但两端参数不一致时客户端会立刻失败（不静默跑）。");
        }
    }

    /** 外部模式的前置检查：连不上就别跑（跑完只会得到一堆失败，而那些吞吐不能当承载量）。 */
    private static boolean canConnect(String host, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (IOException e) {
            Report.line("    连接失败：" + e);
            return false;
        }
    }

    /**
     * 开 {@code conns} 条连接，各自尽可能快地做"发一条请求 → 读一条响应"，直到 {@code seconds} 到点。
     * <p>
     * 每个线程持有自己的直方图，结束后合并 —— 让所有线程往同一个直方图里 record 会把
     * 测量工具自己变成瓶颈（而那正是我们要测的东西）。
     */
    private static void drive(LoadMode mode, TransportKind transport, String host, int port, int conns,
                              int seconds, int payloadBytes, int timeoutMs, int inFlight, LatencyHistogram target,
                              Counters counters)
            throws InterruptedException {
        CountDownLatch ready = new CountDownLatch(conns);
        CountDownLatch done = new CountDownLatch(conns);
        for (int i = 0; i < conns; i++) {
            int connIndex = i;
            Thread t = new Thread(() -> {
                LatencyHistogram local = new LatencyHistogram();
                long trips = 0;
                long failures = 0;
                // 帧只编一次：载荷在整轮里不变（泳道模式的值用连接序号区分，也已经固定），
                // 把它放进循环里等于每轮多一次编码开销 —— 那会混进"服务端有多快"的读数里。
                byte[] payload = mode.payload(payloadBytes, connIndex);
                byte[] frame = mode.encodeFrame(payload);
                ready.countDown();
                try (Link link = openLink(transport, host, portForConnection(connIndex), timeoutMs)) {
                    if (transport.usesClaim()) {
                        // 认领必须发生在【这一条】连接上：服务端的会话由数据报的源地址
                        // （= 本连接的本地端口）决定，换一条连接就是换一个会话 —— 而新的那条
                        // 未认领，业务消息会被整包丢弃（现象是"所有请求都超时"）。
                        claimSession((ClaimableLink) link, host, timeoutMs);
                    }
                    // 【窗口必须从"这条连接准备好"开始，不能从"线程启动"开始】（2026-10-20 实测踩到）。
                    // 旧写法在 for 循环外算 deadline，于是建连 + 认领的耗时被算进测量窗口：
                    // UDP/KCP 在 20% 丢包下认领要重试（每次重试最多等 --timeout=3s），
                    // 一条连接就能把 3s 的窗口吃光 —— 现象是「0 往返/秒、失败=0」，
                    // 读起来像"服务端不干活"，实际是"窗口被准备动作吃没了"。
                    // 广播模式早就是这么做的（见 driveBroadcast 的 windowStartNanos）。
                    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
                    if (inFlight > 1) {
                        long[] pipelined = drivePipelined(link, frame, payload, mode, inFlight, deadlineNanos,
                                local, counters, transport, timeoutMs);
                        trips += pipelined[0];
                        failures += pipelined[1];
                    } else {
                        while (System.nanoTime() < deadlineNanos) {
                            long t0 = System.nanoTime();
                            try {
                                link.sendFrame(frame);
                                byte[] response = link.receiveBody(mode.responseType());
                                long micros = (System.nanoTime() - t0) / 1000;
                                String reason = mode.failureReason(payload, response);
                                if (reason != null) {
                                    // 响应内容不对：这是真故障（两条链路一致），结束本连接的窗口。
                                    failures++;
                                    if (counters != null) {
                                        counters.firstFailure().compareAndSet(null, reason);
                                    }
                                    break;
                                }
                                local.record(micros);
                                trips++;
                            } catch (SocketTimeoutException e) {
                                failures++;
                                if (counters != null) {
                                    counters.firstFailure().compareAndSet(null,
                                            timeoutReason(transport, timeoutMs));
                                }
                                // 两种链路在这里分道：TCP 超时=故障（结束窗口），UDP 超时=丢包（继续）。
                                if (!link.continueAfterTimeout()) {
                                    break;
                                }
                            } catch (IOException e) {
                                // 连接层失败（TCP 断连 / UDP 收到 ICMP 不可达）：两条链路都结束窗口。
                                failures++;
                                if (counters != null) {
                                    counters.firstFailure().compareAndSet(null, "连接层失败：" + e);
                                }
                                break;
                            }
                        }
                    }
                } catch (IOException e) {
                    // 建连失败（TCP 拒绝 / 本地端口耗尽）或认领失败：一次失败只计一次。
                    failures++;
                    if (counters != null) {
                        counters.firstFailure().compareAndSet(null, "建连或认领失败：" + e);
                    }
                } finally {
                    if (counters != null) {
                        counters.roundTrips().addAndGet(trips);
                        counters.errors().addAndGet(failures);
                    }
                    if (target != null && trips > 0) {
                        synchronized (target) {
                            target.merge(local);
                        }
                    }
                    done.countDown();
                }
            }, "own-engine-load-" + i);
            t.setDaemon(true);
            t.start();
        }
        ready.await(10, TimeUnit.SECONDS);
        // 上限要覆盖"最坏情况下的准备动作"：认领最多 3 轮 × 3 次 × --timeout（默认 3s ≈ 27s），
        // 再加测量窗口本身。旧值 seconds+30 在 10s 档只剩 30s 余量，20% 丢包时会卡在边界上。
        if (!done.await(seconds + 60L, TimeUnit.SECONDS)) {
            // 不能静默：await 超时说明有线程还在跑，此时读到的计数是"半截的"，
            // 而它会被当成"这一档只有这么多吞吐"（假结论）。
            Report.line("    ⚠ 有连接在 " + (seconds + 60L) + "s 内没有结束（准备动作或收尾卡住）："
                    + "本窗口的计数可能不完整，不要把它当承载量。");
        }
    }

    /**
     * <b>流水线（{@code --in-flight=N}）</b>：同一时刻保持 N 条请求在途，响应按发送顺序配对。
     *
     * <h2>为什么要这个形状</h2>
     * 串行"发一条等一条"（{@code --in-flight=1}，默认）量的是<b>往返延迟</b>，
     * 它在物理上就把吞吐钉在 {@code 1/RTT} 上 —— 吞吐上不去往往是"模型串行"，不是"服务端不行"。
     * 真实客户端（尤其帧同步）会同时有多条上行在途，这时才量得到窗口、排队与服务端并发处理能力。
     *
     * <h2>为什么只允许可靠有序链路（TCP / KCP）</h2>
     * 这里用"发送顺序 = 响应顺序"来配对（{@link java.util.ArrayDeque} 存发送时刻）。
     * TCP 与 KCP 都保证有序，所以第 i 个响应必然对应第 i 个请求。裸 UDP 会乱序与丢包，
     * 同一个假设立刻失效 —— 那种语义（最新优先、丢了就丢）由 {@code --mode=broadcast} 的
     * {@code state} 语义表达，不该用本方法硬凑。所以在参数校验里就把 UDP 挡掉了。
     *
     * <h2>延迟口径</h2>
     * 记的是<b>单条请求</b>的"发出 → 收到自己的响应"（不是"从开始等到现在"）：
     * 队列里存的是那条请求的发送时刻。所以在途越多、排队越长，p99 会随之抬高 —— 这正是要观测的东西。
     *
     * @return {@code {往返数, 失败数}}
     */
    private static long[] drivePipelined(Link link, byte[] frame, byte[] payload, LoadMode mode, int inFlight,
                                         long deadlineNanos, LatencyHistogram local, Counters counters,
                                         TransportKind transport, int timeoutMs) throws IOException {
        java.util.ArrayDeque<Long> sentAt = new java.util.ArrayDeque<>();
        long trips = 0;
        long failures = 0;
        // 先把窗口填满：否则前 N-1 条响应会"没有对应请求"可配。
        for (int i = 0; i < inFlight; i++) {
            link.sendFrame(frame);
            sentAt.addLast(System.nanoTime());
        }
        while (System.nanoTime() < deadlineNanos) {
            long t0 = sentAt.removeFirst();
            try {
                byte[] response = link.receiveBody(mode.responseType());
                String reason = mode.failureReason(payload, response);
                if (reason != null) {
                    failures++;
                    if (counters != null) {
                        counters.firstFailure().compareAndSet(null, reason);
                    }
                    break;
                }
                local.record((System.nanoTime() - t0) / 1000);
                trips++;
            } catch (SocketTimeoutException e) {
                failures++;
                if (counters != null) {
                    counters.firstFailure().compareAndSet(null, timeoutReason(transport, timeoutMs));
                }
                // 可靠有序链路上"响应超时"意味着这条连接已经不可用（重传也救不回来），
                // 继续发只会把超时刷成噪音；裸 UDP 到不了这里（参数校验已挡掉）。
                if (!link.continueAfterTimeout()) {
                    break;
                }
            }
            // 补一条进窗口（窗口里始终保持 inFlight 条在途）。
            if (System.nanoTime() < deadlineNanos) {
                link.sendFrame(frame);
                sentAt.addLast(System.nanoTime());
            }
        }
        return new long[]{trips, failures};
    }

    /**
     * 广播模式的驱动：每条连接<b>只收不发</b>（订阅与补帧除外），直到 {@code seconds} 到点。
     *
     * <h2>与 {@link #drive} 的三点根本差别（别把两者混起来看）</h2>
     * <ol>
     *   <li><b>不产生"往返"</b>：帧是服务端定时推的，客户端发的只有一次订阅（帧同步语义下
     *       还有 NACK）。所以这里的吞吐是<b>到达帧/秒</b>，不是"往返/秒" ——
     *       两者不能比较（一个由服务端帧率决定，一个由客户端发压速度决定）。</li>
     *   <li><b>延迟口径不同</b>：这里量的是"服务端发出 → 客户端收到"的<b>单向延迟</b>
     *       （用帧体里的 {@code sentAtNanos}），不是 RTT。</li>
     *   <li><b>失败的口径不同</b>：丢帧由<b>序号缺口</b>判定（与时间无关），
     *       而不是由"等超时"判定 —— 后者会把"服务端卡了一下"也算成丢帧。</li>
     * </ol>
     *
     * <h2>两种语义的差别只在一处</h2>
     * 帧同步（{@link OwnEngineBroadcastProtocol.Semantics#FRAME}）下发现缺口就发 NACK；
     * 状态同步（{@code STATE}）下什么都不做（下一帧的状态会覆盖）。共用同一套序号与延迟统计，
     * 所以两种语义的数字是同一个模型下的对比。
     *
     * @param frameLatency 帧延迟直方图（可为 {@code null} = 预热轮，只收不记）
     * @param counters     计数器（可为 {@code null} = 预热轮）
     */
    private static void driveBroadcast(TransportKind transport, String host, int port, int conns, int seconds,
                                       int payloadBytes, int timeoutMs, int frameRateHz,
                                       OwnEngineBroadcastProtocol.Semantics semantics,
                                       LatencyHistogram frameLatency, BroadcastCounters counters)
            throws InterruptedException {
        CountDownLatch ready = new CountDownLatch(conns);
        CountDownLatch done = new CountDownLatch(conns);
        for (int i = 0; i < conns; i++) {
            int connIndex = i;
            Thread t = new Thread(() -> {
                LatencyHistogram local = new LatencyHistogram();
                BroadcastStats stats = new BroadcastStats();
                ready.countDown();
                try (Link link = openLink(transport, host, portForConnection(connIndex), timeoutMs)) {
                    // 认领与订阅是"准备动作"：它们的失败要单独算，否则会被读成"帧率低"。
                    claimSession((ClaimableLink) link, host, timeoutMs);
                    stats.expected = subscribe(link, payloadBytes, frameRateHz);
                    // 【窗口必须从"订阅完成"开始】准备动作（认领 + 订阅，丢包时还要重试）
                    // 不能算进测量窗口 —— 否则"订阅慢"会被读成"帧率低"，
                    // 而实测踩到：5% 丢包下重试吃掉 2s，5s 的窗口只剩 3s 的帧。
                    long windowStartNanos = System.nanoTime();
                    long deadlineNanos = windowStartNanos + TimeUnit.SECONDS.toNanos(seconds);
                    while (System.nanoTime() < deadlineNanos) {
                        byte[] body;
                        try {
                            body = link.receiveBody(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ);
                        } catch (SocketTimeoutException e) {
                            // 帧是"定时推"的：超时意味着这一段时间里一帧都没来。
                            // 单次超时先记 stall 继续（调度抖动）；连续 3 次才判定服务端停了。
                            stats.stalls++;
                            if (++stats.consecutiveStalls >= 3) {
                                stats.failure = "连续 " + stats.consecutiveStalls + " 次等待超时（每次 "
                                        + timeoutMs + "ms）没有收到任何帧：服务端推帧停了？";
                                break;
                            }
                            continue;
                        }
                        String cmd = cmdOf(body);
                        if (OwnEngineBroadcastProtocol.NACK_CMD.equals(cmd)) {
                            // 补帧请求的应答：**只表示服务端处理了那次 NACK**，补发出来的帧
                            // 会作为普通 FRAME 到达（见 requestReplay 的注释）。
                            // 这里必须消费掉它，否则下一轮 receiveFrame 会把它当成"意外的帧"。
                            continue;
                        }
                        if (!OwnEngineBroadcastProtocol.FRAME_CMD.equals(cmd)) {
                            stats.failure = "收到的帧 cmd 不是 " + OwnEngineBroadcastProtocol.FRAME_CMD
                                    + "，而是 " + cmd;
                            break;
                        }
                        BroadcastFrame frame = decodeFrame(payloadOf(body));
                        stats.consecutiveStalls = 0;
                        stats.frames++;
                        long latencyMicros = (System.nanoTime() - frame.sentAtNanos) / 1000;
                        if (latencyMicros >= 0) {
                            local.record(latencyMicros);
                        }
                        if (frame.seq == stats.expected) {
                            stats.expected++;
                        } else if (frame.seq > stats.expected) {
                            // 缺口 = 丢帧（判定与时间无关，这是与"等超时"最大的差别）。
                            long missing = frame.seq - stats.expected;
                            stats.lost += missing;
                            if (semantics == OwnEngineBroadcastProtocol.Semantics.FRAME) {
                                requestReplay(link, stats.expected, frame.seq - 1, stats);
                            }
                            stats.expected = frame.seq + 1;
                        } else {
                            // seq 落在期望值之前：要么是重复，要么是**补帧到了**。
                            // 补帧是我们自己要来的，所以算"已恢复"而不是"乱序"。
                            stats.recovered++;
                        }
                    }
                    stats.windowNanos = System.nanoTime() - windowStartNanos;
                } catch (IOException e) {
                    stats.failure = "建连 / 认领 / 订阅失败：" + e;
                } finally {
                    if (counters != null) {
                        counters.merge(stats);
                    }
                    if (frameLatency != null && stats.frames > 0) {
                        synchronized (frameLatency) {
                            frameLatency.merge(local);
                        }
                    }
                    done.countDown();
                }
            }, "own-engine-broadcast-" + i);
            t.setDaemon(true);
            t.start();
        }
        ready.await(10, TimeUnit.SECONDS);
        done.await(seconds + 30L, TimeUnit.SECONDS);
    }

    /**
     * 订阅（请求-应答，最多重试 3 次），返回服务端将要发出的第一帧序号。
     * <p>
     * <b>为什么要应答而不是"发完就当订阅成功"</b>：订阅请求本身是一个数据报，它也可能丢。
     * 没有应答时"订阅丢了"与"服务端没在推"完全同形（都是"一帧都没来"），
     * 而这两者的处置相反（重发订阅 vs 查服务端）。
     */
    private static long subscribe(Link link, int payloadBytes, int frameRateHz) throws IOException {
        PbCodec codec = broadcastCodec;
        if (codec == null) {
            throw new IOException("广播模式未加载夹具（内部错误：main 里应先加载 "
                    + OwnEngineBroadcastProtocol.MAPPING_FILE + "）");
        }
        ProtobufMessage request = codec.newRequest(OwnEngineBroadcastProtocol.SUBSCRIBE_CMD);
        request.putInt(OwnEngineBroadcastProtocol.FIELD_FRAME_RATE_HZ, frameRateHz);
        request.putInt(OwnEngineBroadcastProtocol.FIELD_PAYLOAD_BYTES, payloadBytes);
        byte[] frame = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ,
                OwnEngineBroadcastProtocol.SUBSCRIBE_CMD, codec.encode(request));

        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            link.sendFrame(frame);
            try {
                long nextExpected = -1;
                // 【ack 之前可能已经来了帧】定时器是"第一个订阅者"起的，所以后续连接在
                // 等自己的 ack 时，别人的帧已经在路上（2026-10-19 实测踩到：
                // 现象是「订阅应答的 cmd 不是 B_3，而是 B_4」）。这些帧必须被消费掉，
                // 并把"期望序号"推到它们之后 —— 否则主循环会把它们当成"意外的帧"，
                // 或者把 ack 当成帧。
                for (int guard = 0; guard < 10_000; guard++) {
                    byte[] body = link.receiveBody(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ);
                    String cmd = cmdOf(body);
                    if (OwnEngineBroadcastProtocol.FRAME_CMD.equals(cmd)) {
                        BroadcastFrame early = decodeFrame(payloadOf(body));
                        nextExpected = Math.max(nextExpected, early.seq + 1);
                        continue;
                    }
                    if (!OwnEngineBroadcastProtocol.SUBSCRIBE_CMD.equals(cmd)) {
                        throw new IOException("订阅应答的 cmd 既不是 "
                                + OwnEngineBroadcastProtocol.SUBSCRIBE_CMD + " 也不是 "
                                + OwnEngineBroadcastProtocol.FRAME_CMD + "，而是 " + cmd);
                    }
                    byte[] protobuf = payloadOf(body);
                    Message ack = codec.decodeResponse(OwnEngineBroadcastProtocol.SUBSCRIBE_CMD, protobuf);
                    int effectiveRate = ack.getInt(OwnEngineBroadcastProtocol.FIELD_FRAME_RATE_HZ);
                    if (effectiveRate != frameRateHz) {
                        // 服务端保留了首个订阅者的帧率：那意味着"我按 X Hz 数、它按 Y Hz 发"，
                        // 数字会全错。必须响亮。
                        throw new IOException("服务端生效帧率是 " + effectiveRate + "Hz，而本次请求的是 "
                                + frameRateHz + "Hz（引擎里已有别的参数在跑？请分两次起引擎）");
                    }
                    long firstSeq = ack.getLong(OwnEngineBroadcastProtocol.FIELD_FIRST_SEQ);
                    return Math.max(firstSeq, nextExpected);
                }
                throw new IOException("订阅应答之前连续收到 10000 帧都没等到 ack（帧率异常？）");
            } catch (SocketTimeoutException e) {
                last = e;
            }
        }
        throw new IOException("订阅请求重试 3 次都没有应答（订阅请求被丢？会话未认领？）", last);
    }

    /**
     * 帧同步语义下：请求补发 {@code [from, to]}，<b>只发不读</b>。
     * <p>
     * <b>为什么不在方法里等 ack</b>（2026-10-19 实测踩到）：补发的帧与 ack 在同一条 socket 上，
     * 顺序不确定。第一版在这里"读到 ack 才返回、顺手把先到的帧存进 pending"，
     * 结果<b>先到帧</b>时 ack 就留在了流里 —— 下一轮主循环把它当成"意外的帧"
     * （现象：{@code 收到的帧 cmd 不是 B_4，而是 B_5}），整条连接提前结束，
     * 数字小了一个数量级。
     * <p>
     * 所以这里只负责"发"：ack 由主循环按 cmd 消费掉（它不携带任何统计需要的量 ——
     * 补成功了几帧由 {@code recovered} 回答，补不上则由 {@code lost > recovered} 回答）。
     */
    private static void requestReplay(Link link, long from, long to, BroadcastStats stats)
            throws IOException {
        PbCodec codec = broadcastCodec;
        if (codec == null) {
            throw new IOException("广播模式未加载夹具（内部错误）");
        }
        ProtobufMessage request = codec.newRequest(OwnEngineBroadcastProtocol.NACK_CMD);
        request.putLong(OwnEngineBroadcastProtocol.FIELD_FROM_SEQ, from);
        request.putLong(OwnEngineBroadcastProtocol.FIELD_TO_SEQ, to);
        stats.nacks++;
        link.sendFrame(MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ,
                OwnEngineBroadcastProtocol.NACK_CMD, codec.encode(request)));
    }

    /** 帧体 → 结构。 */
    private static BroadcastFrame decodeFrame(byte[] protobuf) throws IOException {
        PbCodec codec = broadcastCodec;
        if (codec == null) {
            throw new IOException("广播模式未加载夹具（内部错误）");
        }
        Message frame = codec.decodeResponse(OwnEngineBroadcastProtocol.FRAME_CMD, protobuf);
        return new BroadcastFrame(frame.getLong(OwnEngineBroadcastProtocol.FIELD_SEQ),
                frame.getLong(OwnEngineBroadcastProtocol.FIELD_SENT_AT_NANOS),
                frame.getInt(OwnEngineBroadcastProtocol.FIELD_PAYLOAD_BYTES));
    }

    /** 一条 CmdPb 响应帧 body 里的 cmd 文本。 */
    private static String cmdOf(byte[] body) throws IOException {
        int cmdLength = body.length == 0 ? 0 : (body[0] & 0xFF);
        if (body.length < 1 + cmdLength) {
            throw new IOException("CmdPb 帧太短，读不出 cmd：body=" + body.length + " 字节");
        }
        return new String(body, 1, cmdLength, StandardCharsets.US_ASCII);
    }

    /** 一条 CmdPb 响应帧 body 里的 protobuf 载荷（cmd 之后的部分）。 */
    private static byte[] payloadOf(byte[] body) throws IOException {
        int cmdLength = body.length == 0 ? 0 : (body[0] & 0xFF);
        if (body.length < 1 + cmdLength) {
            throw new IOException("CmdPb 帧太短，读不出载荷：body=" + body.length + " 字节");
        }
        byte[] protobuf = new byte[body.length - 1 - cmdLength];
        System.arraycopy(body, 1 + cmdLength, protobuf, 0, protobuf.length);
        return protobuf;
    }

    /** 收到的一帧。 */
    private record BroadcastFrame(long seq, long sentAtNanos, int payloadBytes) {
    }

    /**
     * 一条广播连接在一个窗口里的统计（单线程，不需要原子）。
     * <p>
     * <b>为什么是"普通字段"而不是原子类型</b>：每个线程各持一份，窗口结束时才合并进
     * {@link BroadcastCounters} —— 与 {@code drive} 里"每线程一个直方图"同一判据
     * （共享热字段会把测量工具自己变成瓶颈）。
     */
    private static final class BroadcastStats {
        long expected;
        long frames;
        long lost;
        long recovered;
        long nacks;
        long stalls;
        int consecutiveStalls;
        String failure;
        /** 本线程的测量窗口长度（从"订阅完成"算起）；0 = 没进到循环（准备动作就失败了）。 */
        long windowNanos;

        void mergeInto(BroadcastCounters counters) {
            counters.frames.addAndGet(frames);
            counters.lost.addAndGet(lost);
            counters.recovered.addAndGet(recovered);
            counters.nacks.addAndGet(nacks);
            counters.stalls.addAndGet(stalls);
            if (windowNanos > 0) {
                // 只统计"真的进了测量循环"的连接：准备动作就失败的连接没有窗口，
                // 把它算进平均会把分母拉小、帧率虚高。
                counters.windowNanos.addAndGet(windowNanos);
                counters.windowedConnections.incrementAndGet();
            }
            if (failure != null) {
                counters.firstFailure.compareAndSet(null, failure);
            }
        }
    }

    /** 多连接合并后的广播计数器。 */
    private static final class BroadcastCounters {
        final AtomicLong frames = new AtomicLong();
        final AtomicLong lost = new AtomicLong();
        final AtomicLong recovered = new AtomicLong();
        final AtomicLong nacks = new AtomicLong();
        final AtomicLong stalls = new AtomicLong();
        final AtomicLong windowNanos = new AtomicLong();
        final AtomicLong windowedConnections = new AtomicLong();
        final AtomicReference<String> firstFailure = new AtomicReference<>();

        /**
         * 每条连接的平均测量窗口（秒）。0 = 没有任何连接进到测量循环。
         * <p>
         * <b>为什么用"平均窗口"而不是"外层 elapsed"</b>：准备动作（认领 + 订阅，丢包时还要重试）
         * 不属于被测负载，把它算进分母会让"订阅慢"看起来像"帧率低"。
         */
        double averageWindowSeconds() {
            long count = windowedConnections.get();
            return count == 0 ? 0.0 : (windowNanos.get() / (double) count) / 1_000_000_000.0;
        }

        void merge(BroadcastStats stats) {
            stats.mergeInto(this);
        }
    }

    /**
     * 上行帧按需压成压缩外层（帧压缩 S2，{@code --compress-min-bytes}）。
     *
     * <p>
     * <b>三种链路共用这一份判据</b>（TCP / UDP / KCP 的 {@code sendFrame} 都调它）：
     * 压缩规则写三遍必然漂移，而漂移的表现是"某条链路的数字不对劲、另一条正常"，
     * 读报告的人只会怀疑链路，不会怀疑工具。
     *
     * <p>
     * {@code compressMinBodyBytes == 0}（默认）时<b>原样返回同一个数组</b>，
     * 线上字节与改造前逐字节一致 —— 这是 base 线（历史留底）能继续比较的前提。
     *
     * @param frame 已编码的明文帧（{@code [int32 length][byte type][...]}）
     * @return 待写入链路的字节（可能已压缩；关闭或压不动时就是 {@code frame} 本身）
     */
    private static byte[] compressIfEnabled(byte[] frame) {
        if (compressMinBodyBytes <= 0) {
            // 关闭时不碰计数器：base 线的热路径与改造前完全一致（也不留下"压了 0 帧"的噪声）。
            return frame;
        }
        uplinkFrames.incrementAndGet();
        if (frame.length > MessageCodec.LENGTH_FIELD_BYTES
                && frame[MessageCodec.LENGTH_FIELD_BYTES] == CLAIM_TYPE) {
            // 【认领帧永不压缩】引擎在"拆帧之前"就按数据报的原始形状校验认领帧
            // （{@code UdpClaimProtocol.isClaimFrame}：必须是 22 字节、类型字节在固定位置），
            // 压成 103 后类型字节变成 103、长度也变了 → 整包被当成非法数据报丢弃，
            // 现象是"认领永远超时"，而两边都不报错。它与帧压缩是两条互不相干的协议。
            return frame;
        }
        byte[] wire = MessageCodec.maybeCompress(frame, compressMinBodyBytes);
        if (wire != frame) {
            uplinkCompressedFrames.incrementAndGet();
        }
        return wire;
    }

    /**
     * 服务端压缩指标的探针实现（只做累加，见 {@link EngineMetrics} 的性能约定）。
     * <p>
     * <b>为什么放在压测工具里而不是 engine-demo</b>：T1 要的是"这一轮跑出来的数字"，
     * 探针必须与压测同一进程、同一生命周期（{@code setMetrics} 在 {@code start()} 之前）。
     * 一个能长期跑的样例实现是 T2 的事。
     * <p>
     * 只覆写三个方法：压缩帧（灰度判据）、明文 CmdPb（升级率）、出站字节（压缩收益）。
     * 其余回调保持空方法 —— 热路径上多一个空调用就是纯开销。
     */
    static final class CompressionProbeMetrics implements EngineMetrics {

        @Override
        public void onCompressedFrame(boolean ok, int wireBytes, int plainBytes) {
            if (ok) {
                serverCompressedFramesOk.incrementAndGet();
            } else {
                serverCompressedFramesRejected.incrementAndGet();
            }
        }

        @Override
        public void onCleartextCmdPbRequest(byte msgType) {
            serverCleartextCmdPb.incrementAndGet();
        }

        @Override
        public void onOutboundBytes(int bytes) {
            serverOutboundBytes.addAndGet(bytes);
        }
    }

    /**
     * 一条连接的收发通道：把"帧怎么送达"（传输层）与压测循环（发什么、断言什么、记什么延迟）
     * 分开。
     *
     * <p>
     * 两种实现的差别只在传输层（TCP 字节流 vs UDP 数据报），上层完全共用 —— 这正是
     * {@code --transport=tcp|udp} 的数字可比的前提。帧的<b>编码</b>也不在实现里
     * （见 {@link LoadMode#encodeFrame}），实现只负责搬运。
     */
    private interface Link extends AutoCloseable {

        /** 发出一整帧。 */
        void sendFrame(byte[] frame) throws IOException;

        /** 收一帧，返回类型字节之后的 body（并校验长度前缀与类型）。 */
        byte[] receiveBody(byte expectedType) throws IOException;

        /**
         * 单次往返超时之后，是否继续压这条连接。
         *
         * <p>
         * <b>两种链路的答案必须不同</b>：TCP 上"超时"是故障（连接可能已经废了），
         * 继续压只会得到一串超时、把 errors 刷成一个没有信息量的数字；裸 UDP 上没有重传，
         * 丢一个数据报是<b>链路特性</b>而不是故障 —— 结束整条连接的窗口会把
         * "丢了万分之一的包"放大成"这条连接废了"，于是 UDP 的吞吐数字取决于"有没有丢过包"
         * 而不是"丢了多少"。所以 UDP 超时后继续压，errors 就是<b>丢包计数</b>。
         */
        boolean continueAfterTimeout();

        @Override
        void close();
    }

    /**
     * “需要先认领”的链路（裸 UDP / KCP）：认领帧与应答的<b>形状相同</b>（22 / 6 字节），
     * 只是载体不同（数据报 vs 一条 KCP 消息）。
     * <p>
     * 抽出这个接口是为了让 {@code claimSession} 只有一份实现 —— 两份认领逻辑必然漂移，
     * 而漂移的表现是“某条链路一直 BAD_TOKEN / 一直超时”，两边都不报错。
     */
    private interface ClaimableLink extends Link {

        /** 收一条认领应答，返回结果码（0=OK / 1=BAD_TOKEN / 2=EXPIRED / 3=ALREADY_USED / 4=BAD_VERSION）。 */
        int receiveClaimAck() throws IOException;

        /**
         * 记住签发凭证的那条可靠通道（TCP），由 {@link #close()} 负责关闭。
         * <p>
         * 重登时会换一条：实现必须先关掉上一条，否则每轮重试泄漏一个 TCP socket。
         */
        void keepReliableLink(TcpLink reliable);
    }

    /** 裸 TCP 链路：一条连接一个 {@link Socket}。 */
    private static final class TcpLink implements Link {

        private final Socket socket;
        private final DataOutputStream out;
        private final DataInputStream in;

        TcpLink(String host, int port, int timeoutMs) throws IOException {
            this.socket = new Socket(host, port);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(timeoutMs);
            this.out = new DataOutputStream(socket.getOutputStream());
            this.in = new DataInputStream(socket.getInputStream());
        }

        @Override
        public void sendFrame(byte[] frame) throws IOException {
            out.write(compressIfEnabled(frame));
            out.flush();
        }

        /**
         * 从流里读一帧。
         * <p>
         * 按长度前缀读满再交给 {@link #parseBody}：解析只有一份，TCP 与 UDP 的差别只在
         * "一帧的边界从哪来"（流要靠长度前缀，UDP 靠数据报）。
         */
        @Override
        public byte[] receiveBody(byte expectedType) throws IOException {
            int declared = in.readInt();
            if (declared < 1 || declared > MessageCodec.MAX_PACKET_BYTES) {
                throw new IOException("响应长度不合理：length=" + declared
                        + "（上限 " + MessageCodec.MAX_PACKET_BYTES + "）");
            }
            byte[] frame = new byte[4 + declared];
            writeInt(frame, 0, declared);
            in.readFully(frame, 4, declared);
            return parseBody(frame, frame.length, expectedType);
        }

        @Override
        public boolean continueAfterTimeout() {
            return false;
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 关闭本身不该抛错：对端已经断了也要能正常收尾。
            }
        }
    }

    /** 裸 UDP 链路：一条连接一个本地端口，一个数据报一条完整帧。 */
    private static final class UdpLink implements ClaimableLink {

        private final DatagramSocket socket;
        private final InetSocketAddress target;
        /**
         * 接收缓冲：一个数据报必须能整条装下，否则被内核静默截断。
         * <p>
         * 大小由 {@code --inByteNumLimit} 决定（= 4 + 那个值，与引擎侧自动值同口径）。
         */
        private final byte[] receiveBuffer;

        /**
         * 签发本会话认领凭证的那条<b>可靠通道</b>（TCP），必须<b>活到本连接结束</b>。
         * <p>
         * <b>为什么不能"登录完就关"</b>（2026-10-19 实测踩到，代价是整轮数字失真）：
         * 引擎侧的 D5 不变量是"<b>可靠通道断了，它对应的 UDP 会话就不能再发业务消息</b>" ——
         * 认领把 UDP 会话绑到了这条 TCP 会话上，而<b>每个已认领的业务数据报</b>都要现查
         * "归属还在不在"。所以登录后立刻关掉 TCP 的后果是：
         * <ol>
         *   <li>第一条业务数据报就被判"归属已不在"→ 丢包 + 关 UDP 会话；</li>
         *   <li>客户端看到的是超时，于是把"跑不通"读成"丢包/容量不足"；</li>
         *   <li>实测症状：吞吐从 29 653 掉到 <b>998 往返/秒</b>、`失败=2`（每个连接一次），
         *       引擎日志里是 {@code 认领它的可靠会话 sessionId=N 已经不在}。</li>
         * </ol>
         * 真实客户端也是这个形状：玩家登录后 TCP 一直连着，实时通道才有身份。
         * 所以这里持有它，并在 {@link #close()} 里一起关。
         */
        private TcpLink reliableLink;

        UdpLink(String host, int port, int timeoutMs) throws IOException {
            // 绑本地随机端口 = 服务端一个会话（引擎按数据报源地址索引会话）。
            this.socket = new DatagramSocket();
            this.socket.setSoTimeout(timeoutMs);
            this.target = new InetSocketAddress(host, port);
                this.receiveBuffer = new byte[receiveBufferBytes()];
            }

        /**
         * 记住签发凭证的那条可靠通道，由 {@link #close()} 负责关闭。
         * <p>
         * <b>为什么在"登录成功之前"就交过来</b>：登录/认领失败时会抛异常，而这条连接必须
         * 照样被关掉（否则每个失败的连接泄漏一个 TCP socket）。所以调用方一创建它就挂上来，
         * 生命周期只由本对象的 {@code close()} 决定，不依赖"认领是否成功"。
         */
        @Override
        public void keepReliableLink(TcpLink reliable) {
            // 重登时换一条：先把上一条关掉，否则每轮重试泄漏一个 TCP socket。
            // 顺序无所谓（关旧的不影响新的），但必须在这里做 —— 调用方只认"最后一条"。
            TcpLink previous = this.reliableLink;
            this.reliableLink = reliable;
            if (previous != null && previous != reliable) {
                previous.close();
            }
        }

        @Override
        public void sendFrame(byte[] frame) throws IOException {
            // 压成压缩外层后一定更小，所以"明文能装进一个数据报"⇒"压缩帧也能装"；
            // 反过来（不压）时长度与改造前完全一致（--compress-min-bytes=0 是 base 线）。
            byte[] wire = compressIfEnabled(frame);
            socket.send(new DatagramPacket(wire, wire.length, target));
        }

        /**
         * 收一个数据报并解出其中的帧。
         * <p>
         * <b>数据报必须恰好装整数条完整帧</b>：{@link #parseBody} 会校验"长度前缀 == 实到字节数"，
         * 不满足时抛错（而不是像 TCP 那样"等下一段字节补齐"）—— 在 UDP 上等待补齐就是错位，
         * 与引擎侧"半截帧 → 丢弃该数据报"是同一条约定的两侧。
         */
        @Override
        public byte[] receiveBody(byte expectedType) throws IOException {
            DatagramPacket packet = new DatagramPacket(receiveBuffer, receiveBuffer.length);
            socket.receive(packet);
            return parseBody(packet.getData(), packet.getLength(), expectedType);
        }

        /**
         * 收一条认领应答，返回结果码。
         * <p>
         * <b>为什么单独一个方法而不是复用 {@link #receiveBody}</b>：应答的类型是
         * {@code UDP_CLAIM_ACK}(102)，而 {@code receiveBody} 会拿请求的类型去校验 ——
         * 复用就等于"认领应答被当成意外的响应帧"，报错会指向"服务端回错了东西"。
         * 认领是一次性的准备动作，它的应答与业务响应的形状本来就不同（6 字节、1 字节结果码）。
         */
        @Override
        public int receiveClaimAck() throws IOException {
            DatagramPacket packet = new DatagramPacket(receiveBuffer, receiveBuffer.length);
            socket.receive(packet);
            int length = packet.getLength();
            byte[] bytes = packet.getData();
            if (length != CLAIM_ACK_FRAME_BYTES) {
                throw new IOException("认领应答长度不是 " + CLAIM_ACK_FRAME_BYTES + " 字节，实到 " + length
                        + "（长度前缀与实到字节数不一致时也走这里 —— 数据报没落在帧边界上？）");
            }
            if (readInt(bytes, 0) != CLAIM_ACK_FRAME_BYTES - 4 || bytes[4] != CLAIM_ACK_TYPE) {
                throw new IOException("认领应答形状不对：length=" + readInt(bytes, 0)
                        + "，type=" + bytes[4] + "（期望 length=" + (CLAIM_ACK_FRAME_BYTES - 4)
                        + "，type=" + CLAIM_ACK_TYPE + "）");
            }
            return bytes[5] & 0xFF;
        }

        @Override
        public boolean continueAfterTimeout() {
            return true;
        }

        @Override
        public void close() {
            // 先关可靠通道（它一关，引擎侧那条 UDP 会话会跟着被释放），再关本连接 ——
            // 反过来也行（关 UDP 不影响 TCP），但这个顺序让"关的过程"与"真实的玩家下线"同形。
            if (reliableLink != null) {
                reliableLink.close();
            }
            socket.close();
        }
    }

    /**
     * KCP 链路（2026-10-17 加）：一个 {@link KcpConnection} + 一个本地 UDP 端口。
     *
     * <h2>与 {@link UdpLink} 的三点差别</h2>
     * <ol>
     *   <li><b>一条消息 = 一条帧</b>：{@code sendFrame} 一次 {@code KcpConnection.send}；
     *       {@code receiveBody} 一次取一条完整消息。KCP 负责可靠有序与分段，客户端<b>不要</b>
     *       自己拆帧。</li>
     *   <li><b>超时 = 故障</b>：KCP 会重传，所以“等不到响应”不是丢包计数而是真故障
     *       （{@link #continueAfterTimeout()} 返回 {@code false}）。裸 UDP 的“超时 = 丢包”
     *       口径在这里不成立 —— 这正是两种链路的数字不可混比的原因。</li>
     *   <li><b>要认领</b>：与裸 UDP 共用凭证与字节形状，只是认领帧作为第一条 KCP 消息发出。</li>
     * </ol>
     *
     * <h2>conv 怎么选</h2>
     * 每条连接一个随机 32 位非零 conv。服务端的会话键是（源地址, conv），而每条连接都有
     * 自己的本地端口 —— 所以 conv 只要<b>在本进程内</b>不重复即可；随机值让日志里能区分连接。
     */
    private static final class KcpLink implements ClaimableLink {

        /** 一条 KCP 数据报不会超过 MTU；2048 足够覆盖默认 1400 与将来调大。 */
        private static final int RECEIVE_BUFFER_BYTES = 2048;

        /**
         * 等待响应时推进 KCP 时钟的粒度（毫秒）。
         * <p>
         * <b>为什么必须有它</b>：KCP 的重传只发生在 {@code update} 里。若等响应时一直阻塞在
         * {@code socket.receive(整个 timeout)}，丢掉的请求<b>永远不会重传</b> ——
         * 一次丢包就变成“整条连接超时”（这正是 KCP 要避免的）。
         */
        private static final int TICK_MS = 10;

        private final DatagramSocket socket;
        private final InetSocketAddress target;
        private final int conv;
        private final int timeoutMs;
        /**
         * 当前的出站/入站钥匙。{@code null} = 明文。
         * <p>
         * <b>为什么不是 final</b>：每会话密钥要在"登录完成、发出第一个数据报之前"换一次
         * （见 {@link #rekey}）。KCP 状态本身与钥匙无关 —— 分段、重传、序号都不变，
         * 变的只是每个数据报出去时套哪把 AES-GCM。
         */
        private KcpAead aead;
        private KcpAead.Outbound outbound;
        private final KcpConnection connection;
        private final List<byte[]> outbox = new ArrayList<byte[]>();

        /** 签发凭证的可靠通道；生命周期与 {@link UdpLink} 相同（必须活到连接结束）。 */
        private TcpLink reliableLink;

        KcpLink(String host, int port, int timeoutMs, KcpAead aead) throws IOException {
            this.socket = new DatagramSocket();
            this.socket.setSoTimeout(timeoutMs);
            this.timeoutMs = timeoutMs;
            this.aead = aead;
            this.outbound = aead == null ? null : aead.newOutbound();
            this.target = new InetSocketAddress(host, port);
            this.conv = java.util.concurrent.ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
            this.connection = new KcpConnection(conv, (data, offset, length, c) ->
                    outbox.add(java.util.Arrays.copyOfRange(data, offset, offset + length)));
            // 与引擎侧同源：客户端与服务端必须用同一组 KCP 参数（尤其 mtu = 引擎的接收缓冲上限），
            // 所以这里用的是 runBaseline 解析出来的 kcpParams，而不是各写一份默认值。
            kcpParams.applyTo(connection);
        }

        @Override
        public void sendFrame(byte[] frame) throws IOException {
            // 与 TCP / UDP 同一份判据（compressIfEnabled → MessageCodec.maybeCompress）：
            // KCP 的 mtu 是"分段"上限，压缩只减小待发字节数，不会把一帧挤到更多分段里。
            byte[] wire = compressIfEnabled(frame);
            int sent = connection.send(wire, 0, wire.length);
            if (sent != wire.length) {
                throw new IOException("KCP send 只接收了 " + sent + "/" + wire.length
                        + " 字节（消息过大：分段数达到接收窗口上限）");
            }
            connection.update(KcpClock.nowMs());
            connection.flush();
            flushOutbox();
        }

        @Override
        public byte[] receiveBody(byte expectedType) throws IOException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (true) {
                byte[] message = pollMessage();
                if (message != null) {
                    return parseBody(message, message.length, expectedType);
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    throw new SocketTimeoutException("等待 KCP 响应超时（" + timeoutMs + "ms，conv="
                            + Integer.toUnsignedString(conv) + "）");
                }
                socket.setSoTimeout((int) Math.min(remainingMs, TICK_MS));
                try {
                    pumpOneDatagram();
                } catch (SocketTimeoutException e) {
                    // 等待期间推进 KCP 时钟：丢掉的请求必须靠重传补回来，而不是直接超时。
                    connection.update(KcpClock.nowMs());
                    connection.flush();
                    flushOutbox();
                }
            }
        }

        @Override
        public int receiveClaimAck() throws IOException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (true) {
                byte[] message = pollMessage();
                if (message != null) {
                    if (message.length != CLAIM_ACK_FRAME_BYTES) {
                        throw new IOException("认领应答不是 " + CLAIM_ACK_FRAME_BYTES + " 字节，实到 "
                                + message.length + "（一条认领应答必须独占一条 KCP 消息）");
                    }
                    if (readInt(message, 0) != CLAIM_ACK_FRAME_BYTES - 4 || message[4] != CLAIM_ACK_TYPE) {
                        throw new IOException("认领应答形状不对：length=" + readInt(message, 0)
                                + "，type=" + message[4]);
                    }
                    return message[5] & 0xFF;
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    throw new SocketTimeoutException("等待 KCP 认领应答超时（" + timeoutMs + "ms）");
                }
                socket.setSoTimeout((int) Math.min(remainingMs, TICK_MS));
                try {
                    pumpOneDatagram();
                } catch (SocketTimeoutException e) {
                    connection.update(KcpClock.nowMs());
                    connection.flush();
                    flushOutbox();
                }
            }
        }

        @Override
        public void keepReliableLink(TcpLink reliable) {
            TcpLink previous = this.reliableLink;
            this.reliableLink = reliable;
            if (previous != null && previous != reliable) {
                previous.close();
            }
        }

        /**
         * 换成另一把钥匙（每会话密钥），并重置出站 nonce 计数器。
         * <p>
         * <b>必须满足的前提</b>：{@code outbox} 为空、且本连接<b>还没有发出过</b>任何数据报。
         * 违反它会让已经排队/在途的数据报用新钥匙加密，而服务端此刻还只登记着旧钥匙 ——
         * 现象是"认领超时"，且看不出是顺序问题。本工具的调用点
         * （{@code claimSession} 里拿到凭证之后、发认领帧之前）满足这条。
         * <p>
         * <b>为什么不重建连接</b>：会话身份是（源地址, conv），换 socket 就换了源地址，
         * 服务端会当成另一条会话 —— 认领也会跟着白做。
         */
        void rekey(KcpAead next) {
            if (!outbox.isEmpty()) {
                throw new IllegalStateException("rekey 前 outbox 必须为空（还有 " + outbox.size()
                        + " 个数据报没用旧钥匙发出去）");
            }
            this.aead = next;
            this.outbound = next == null ? null : next.newOutbound();
        }

        /**
         * KCP 会重传：超时意味着“重传也救不回来”，继续压只会刷出一串没有信息量的超时。
         */
        @Override
        public boolean continueAfterTimeout() {
            return false;
        }

        @Override
        public void close() {
            if (reliableLink != null) {
                reliableLink.close();
            }
            socket.close();
        }

        private byte[] pollMessage() {
            int peek = connection.peekSize();
            if (peek < 0) {
                return null;
            }
            byte[] message = new byte[peek];
            int length = connection.receive(message, 0, peek);
            return length < 0 ? null : java.util.Arrays.copyOf(message, length);
        }

        private void pumpOneDatagram() throws IOException {
            byte[] buffer = new byte[RECEIVE_BUFFER_BYTES];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            socket.receive(packet);
            byte[] datagram = java.util.Arrays.copyOf(packet.getData(), packet.getLength());
            if (aead != null) {
                try {
                    datagram = aead.decrypt(datagram, 0, datagram.length);
                } catch (javax.crypto.AEADBadTagException e) {
                    throw new IOException("KCP 数据报解不开（客户端与引擎的 kcp.aead 配置不一致？）："
                            + e.getMessage(), e);
                }
            }
            connection.update(KcpClock.nowMs());
            int result = connection.input(datagram, 0, datagram.length);
            if (result != 0) {
                throw new IOException("KCP 拒绝了一个数据报（结果码 " + result
                        + "）：服务端/客户端版本或 conv 不一致？");
            }
            connection.flush();
            flushOutbox();
        }

        private void flushOutbox() throws IOException {
            for (byte[] datagram : outbox) {
                byte[] wire = aead == null
                        ? datagram
                        : aead.encrypt(datagram, 0, datagram.length, outbound);
                socket.send(new DatagramPacket(wire, wire.length, target));
            }
            outbox.clear();
        }
    }

    private static Link openLink(TransportKind transport, String host, int port, int timeoutMs)
            throws IOException {
        switch (transport) {
            case UDP:
                return new UdpLink(host, port, timeoutMs);
            case KCP:
                return new KcpLink(host, port, timeoutMs, kcpAead);
            case TCP:
            default:
                return new TcpLink(host, port, timeoutMs);
        }
    }

    /** 认领帧：{@code [4字节长度=18][UDP_CLAIM=101][版本=1][16字节 token]}，共 22 字节、独占一个数据报 / 一条 KCP 消息。 */
    private static final int CLAIM_FRAME_BYTES = 22;

    /** 认领应答：{@code [4字节长度=2][UDP_CLAIM_ACK=102][1字节结果码]}，共 6 字节。 */
    private static final int CLAIM_ACK_FRAME_BYTES = 6;

    /** 认领帧/应答帧的类型字节与结果码（<b>线上契约</b>，所以写死在这里而不是引引擎常量）。 */
    private static final byte CLAIM_TYPE = 101;

    private static final byte CLAIM_ACK_TYPE = 102;

    private static final int CLAIM_CODE_OK = 0;

    /** {@code ALREADY_USED}：重试路径上它等于成功（见 {@code claimSession}）。 */
    private static final int CLAIM_CODE_ALREADY_USED = 3;

    /**
     * {@code EXPIRED}：票过期（TTL = {@code udp.claimTimeoutMS}）。
     * <p>
     * <b>不能重放同一张票</b>（它已经不可能再成功）—— 必须<b>重新登录</b>拿一张新票。
     * 实测（2026-10-19，20% 丢包）：一轮重试最多 3×{@code --timeout}，很容易超过默认 5s 的 TTL，
     * 于是认领失败、整条连接报废，帧率被读成"广播只能跑 40%"。
     */
    private static final int CLAIM_CODE_EXPIRED = 2;

    /** 认领帧的重试次数：丢包链路上"一次丢包就让整条连接报废"会把容量读数变成运气。 */
    private static final int CLAIM_ATTEMPTS = 3;

    /**
     * 认领的<b>整轮</b>重试次数（每轮 = 重新登录拿一张新票 + 最多 {@link #CLAIM_ATTEMPTS} 次认领帧）。
     * <p>
     * 取值 3 的判据：票的 TTL 是 5s、单次等待上限是 {@code --timeout}（默认 3s），
     * 所以"一轮失败"通常意味着"至少丢了一次"。三轮都失败时，20% 丢包下每轮失败概率约 6%，
     * 三轮全失败 ≈ 0.02% —— 已经低于"回环上偶发"的量级。
     */
    private static final int CLAIM_ROUNDS = 3;

    /**
     * <b>认领这条 UDP 连接</b>（D7）：先经可靠通道（TCP）做一次"测试登录"拿凭证，
     * 再把凭证发成 UDP 的<b>首包</b>。
     *
     * <h2>为什么必须走可靠通道</h2>
     * 引擎侧"未认领的 UDP 会话什么都不通"（连心跳都被整包丢弃），而凭证只能由
     * {@code ServerContext.completeLogin} 签发 —— 它必须发生在一条<b>已完成登录</b>的可靠通道上。
     * 所以这里先连 TCP（{@link #claimTcpPort}）发一条 {@link OwnEngineClaimProtocol#CMD}，
     * 扩展侧调 {@code completeLogin} 并把 16 字节凭证编成 hex 回回来。
     *
     * <h2>为什么"换一条连接"不行</h2>
     * 服务端的 UDP 会话由数据报的<b>源地址</b>（= 本连接的本地端口）决定。所以认领必须发生在
     * <b>将要承载压测流量的那条</b> {@link ClaimableLink} 上 —— 另开一条连接认领，只会让新的那条
     * （未认领）继续什么都不通，现象是"所有请求都超时"。
     *
     * <h2>为什么这条 TCP 通道<b>不能</b>在登录后关掉（2026-10-19 实测踩到）</h2>
     * 引擎侧 D5 的不变量是"<b>可靠通道断了，它对应的 UDP 会话就不能再发业务消息</b>" ——
     * 每个已认领的业务数据报都要现查"归属还在不在"。所以"登录完就 {@code close()}"的写法
     * 会让<b>第一条业务数据报</b>就被判"归属已不在"（丢包 + 关会话），客户端看到的是超时。
     * 实测症状：吞吐 29 653 → <b>998 往返/秒</b>、`失败=2`（每连接一次）、引擎日志
     * {@code 认领它的可靠会话 sessionId=N 已经不在}。
     * 真实客户端也是这个形状（登录后 TCP 一直连着），所以这里把可靠通道交给 {@link UdpLink} 持有，
     * 与它同生共死。
     *
     * @param link 将要承载压测流量的 UDP 连接（本地端口 = 服务端那个会话的身份）
     */
    private static void claimSession(ClaimableLink link, String host, int timeoutMs) throws IOException {
        try {
            doClaimSession(link, host, timeoutMs);
            claimsOk.incrementAndGet();
        } catch (IOException e) {
            claimsFailed.incrementAndGet();
            throw e;
        }
    }

    private static void doClaimSession(ClaimableLink link, String host, int timeoutMs) throws IOException {
        if (claimCodec == null) {
            throw new IOException("UDP 模式未加载认领夹具（内部错误：main 里应先加载 "
                    + OwnEngineClaimProtocol.MAPPING_FILE + "）");
        }
        IOException last = null;
        int lastCode = -1;
        for (int round = 1; round <= CLAIM_ROUNDS; round++) {
            // 先建、先交给 link 持有：登录或认领失败时会抛异常，那条 TCP 连接必须照样被关掉
            // （否则每个失败的连接泄漏一个 socket）。生命周期只由 UdpLink.close() 决定。
            // keepReliableLink 会顺手关掉上一轮的连接（重登时换一条，见它的注释）。
            TcpLink reliable = new TcpLink(host, claimTcpPort, timeoutMs);
            link.keepReliableLink(reliable);
            String hex = fetchClaimTicket(reliable);
            byte[] token;
            try {
                token = HexFormat.of().parseHex(hex);
            } catch (IllegalArgumentException e) {
                throw new IOException("测试登录回回来的凭证不是合法 hex（" + preview(hex) + "）", e);
            }
            if (token.length != OwnEngineClaimProtocol.TOKEN_BYTES) {
                throw new IOException("凭证长度不对：" + token.length + " 字节（期望 "
                        + OwnEngineClaimProtocol.TOKEN_BYTES + "）—— 引擎没配 UDP 端点时回的是空串，"
                        + "那种情况下 UDP 链路根本不该被使用");
            }

            // 【每会话密钥：必须在发出第一个数据报之前换钥匙】
            // 服务端在 completeLogin 里用同一份（PSK, 凭证）派生并登记；客户端只有这张票，
            // 所以派生点就在这里。换晚了（比如发完认领帧再换）会让首个数据报用 PSK 加密，
            // 而服务端此刻只认派生钥匙 —— 现象是"认领永远超时"。
            if (kcpAeadPerSession && link instanceof KcpLink) {
                ((KcpLink) link).rekey(KcpSessionKeys.derive(kcpAead, token));
            }

            byte[] frame = claimFrame(token);
            int code = -1;
            int framesSent = 0;
            // 【认领必须重试】认领帧与它的应答都走 UDP：在丢包链路上（--loss）一次丢了就整条连接报废，
            // 而"准备动作失败"与"链路容量不够"是两件事 —— 前者会让 errors 里出现一堆
            // "建连或认领失败"，读的人会以为服务端扛不住（实测踩到：5% 丢包下 conns=1 直接 0 帧）。
            for (int attempt = 1; attempt <= CLAIM_ATTEMPTS; attempt++) {
                link.sendFrame(frame);
                framesSent++;
                try {
                    code = link.receiveClaimAck();
                    break;
                } catch (SocketTimeoutException e) {
                    last = e;
                }
            }
            claimFramesSent.addAndGet(framesSent);
            if (code < 0) {
                last = new IOException("认领帧重试 " + CLAIM_ATTEMPTS + " 次都没有应答"
                        + "（认领帧或它的应答被丢；本机回环上出现它说明引擎没在处理认领）", last);
                continue;
            }
            lastCode = code;
            if (code == CLAIM_CODE_OK || code == CLAIM_CODE_ALREADY_USED) {
                // 【ALREADY_USED 在这里是成功】票是我们自己刚申请的、只有我们持有，
                // 所以"已用过"只可能是"上一次认领帧到了服务端、但应答丢了"（重试路径）。
                // 把它当失败会让"链路丢了一个包"变成"这条连接废了"，而实际上会话已经认领成功。
                claimRoundsUsed.addAndGet(round);
                return;
            }
            if (code == CLAIM_CODE_EXPIRED) {
                // 【EXPIRED 必须重新登录，不能重放同一张票】票的 TTL 就是 udp.claimTimeoutMS
                // （默认 5s），而一轮重试最多要 3×timeout。丢包率高时"两次重试 + 一次成功"
                // 很容易超过 5s —— 实测（20% 丢包）就出现了 EXPIRED，那条连接整个报废，
                // 帧率被读成"广播只能跑 40%"。
                // 真实客户端遇到 EXPIRED 也是重新登录，所以这里照做。
                // 【计数】EXPIRED 的次数就是"认领窗口太紧"的直接证据：窗口够大时它应当为 0。
                claimsExpired.incrementAndGet();
                continue;
            }
            // BAD_TOKEN / BAD_VERSION 是客户端实现问题，重试没有意义。
            break;
        }
        if (lastCode == CLAIM_CODE_EXPIRED || lastCode < 0) {
            throw new IOException("UDP 会话认领在 " + CLAIM_ROUNDS + " 轮（每轮重新登录一次）后仍未成功"
                    + (lastCode == CLAIM_CODE_EXPIRED
                            ? "：最后一轮返回 EXPIRED —— 票的有效期（udp.claimTimeoutMS，默认 5s）"
                                    + "短于「多次重试」的耗时。丢包链路上请把引擎侧 claimTimeoutMS 调大，"
                                    + "或接受「认领失败率」作为一个指标"
                            : "：最后一轮连应答都没收到")
                    + "（0=OK / 1=BAD_TOKEN / 2=EXPIRED / 3=ALREADY_USED / 4=BAD_VERSION）", last);
        }
        throw new IOException("UDP 会话认领被拒：结果码 " + lastCode
                + "（0=OK / 1=BAD_TOKEN / 2=EXPIRED / 3=ALREADY_USED / 4=BAD_VERSION）");
    }

    /**
     * 在<b>已经建好</b>的可靠通道上做一次"测试登录"，返回 16 字节凭证的 hex 文本。
     * <p>
     * 复用 {@link TcpLink}：登录走的就是引擎的 CmdPb 入口（真 protobuf 载荷、真 cmd 分发），
     * 所以这条可靠通道与被测链路用的是同一套帧格式与同一份 {@link MessageCodec}。
     * <p>
     * <b>参数是"连接"而不是"地址"</b>：这条连接在登录之后<b>必须继续活着</b>
     * （引擎侧要拿"归属可靠会话还在不在"来放行业务数据报，见
     * {@link #claimSession} 的 javadoc），所以它的生命周期不能由本方法用
     * try-with-resources 决定 —— 调用方建、调用方的 {@link ClaimableLink} 关。
     *
     * @param login 已连上可靠通道（{@link #claimTcpPort}）的连接
     */
    private static String fetchClaimTicket(TcpLink login) throws IOException {
        ProtobufMessage request = claimCodec.newRequest(OwnEngineClaimProtocol.CMD);
        request.putInt(OwnEngineClaimProtocol.FIELD_VALUE, 1);
        login.sendFrame(MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ,
                OwnEngineClaimProtocol.CMD, claimCodec.encode(request)));

        byte[] body = login.receiveBody(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ);
        int cmdLength = body.length == 0 ? 0 : (body[0] & 0xFF);
        if (body.length < 1 + cmdLength) {
            throw new IOException("测试登录响应太短，读不出 cmd：body=" + body.length + " 字节");
        }
        String cmd = new String(body, 1, cmdLength, StandardCharsets.US_ASCII);
        if (!OwnEngineClaimProtocol.CMD.equals(cmd)) {
            throw new IOException("测试登录响应的 cmd 不是 " + OwnEngineClaimProtocol.CMD + "，而是 " + cmd);
        }
        byte[] protobuf = new byte[body.length - 1 - cmdLength];
        System.arraycopy(body, 1 + cmdLength, protobuf, 0, protobuf.length);
        try {
            return claimCodec.decodeResponse(OwnEngineClaimProtocol.CMD, protobuf)
                    .getString(OwnEngineClaimProtocol.FIELD_TICKET);
        } catch (RuntimeException e) {
            throw new IOException("测试登录响应解不开（cmd=" + OwnEngineClaimProtocol.CMD + "）", e);
        }
    }

    /** 认领帧：{@code [4字节长度][UDP_CLAIM][1字节版本][16字节 token]}，独占一个数据报 / 一条 KCP 消息。 */
    private static byte[] claimFrame(byte[] token) {
        byte[] frame = new byte[CLAIM_FRAME_BYTES];
        writeInt(frame, 0, CLAIM_FRAME_BYTES - 4);
        frame[4] = CLAIM_TYPE;
        frame[5] = 1;
        System.arraycopy(token, 0, frame, 6, token.length);
        return frame;
    }

    /**
     * 从一段字节里解出一帧，返回类型字节之后的 body。
     * <p>
     * 长度字段语义与引擎 {@code AbstractInboundHandler} 的切分一致：{@code length} 是
     * "类型字节之后的字节数"。<b>校验"长度前缀 == 实到字节数"</b>：不等说明流已错位
     * （TCP 断流 / UDP 数据报没落在帧边界上），此时继续跑只会把"协议对不上"变成一堆
     * 无法解释的延迟数字。
     * <p>
     * 类型字节必须与请求同类型，理由同上。
     *
     * @param bytes        一段字节（TCP：按长度前缀读满的一帧；UDP：一个数据报）
     * @param length       {@code bytes} 里有效字节数
     * @param expectedType 期望的响应类型字节
     */
    private static byte[] parseBody(byte[] bytes, int length, byte expectedType) throws IOException {
        if (length < 5) {
            throw new IOException("响应太短：" + length + " 字节（至少要 4 字节长度前缀 + 1 字节类型）");
        }
        int declared = readInt(bytes, 0);
        if (declared != length - 4) {
            throw new IOException("长度前缀与实到字节数不一致：length=" + declared
                    + "，实到=" + (length - 4) + "（TCP 断流，或 UDP 数据报没落在帧边界上）");
        }
        // 【解包规则只有一份】走 MessageCodec.unwrap：明文帧原样返回，103 压缩帧按内层类型解开。
        // 类型校验必须放在【解包之后】—— 服务端开压缩时 type=103，拿 103 与 expectedType 比
        // 会在"一切正常"时抛出"意外的响应帧"，把开压缩的每一轮都判成失败。
        MessageCodec.Unwrapped unwrapped;
        try {
            unwrapped = MessageCodec.unwrap(bytes, 4, length);
        } catch (IllegalStateException e) {
            // 压缩帧不合法 = 流已错位（重连是唯一出路），转成 IOException 让上层按链路故障处理。
            throw new IOException("压缩帧解不开：" + e.getMessage(), e);
        }
        if (serverCompression.enabled()) {
            // 下行压缩的占比是"响应跟随请求真的生效了吗"的唯一判据：占比 0% = 客户端发了 103、
            // 服务端却仍回明文（例如这个会话没被标成支持压缩）。只在服务端开关打开时计数。
            downlinkFrames.incrementAndGet();
            if (bytes[4] == MessageCodec.TYPE_COMPRESSED_ENVELOPE) {
                downlinkCompressedFrames.incrementAndGet();
            }
            // 声明长度含类型字节，所以明文帧体 = length - 1（与引擎的 frame.length - 5 同口径）。
            int plainBodyBytes = length - 1;
            int previousMax = downlinkMaxBodyBytes.get();
            if (plainBodyBytes > previousMax) {
                downlinkMaxBodyBytes.compareAndSet(previousMax, plainBodyBytes);
            }
        }
        if (unwrapped.msgType() != expectedType) {
            throw new IOException("意外的响应帧：type=" + unwrapped.msgType() + "（期望 type=" + expectedType
                    + "，length=" + declared + "）");
        }
        return unwrapped.body();
    }

    /** 超时原因：三种链路的口径不同，必须写清（否则 errors 会被读错）。 */
    private static String timeoutReason(TransportKind transport, int timeoutMs) {
        if (transport == TransportKind.UDP) {
            return "单次往返超过 " + timeoutMs + "ms 未收到响应（裸 UDP 无重传：这是一次丢包，本连接继续压）";
        }
        if (transport == TransportKind.KCP) {
            return "单次往返超过 " + timeoutMs + "ms 未收到响应（KCP 会重传：这是一次真故障，"
                    + "本连接结束窗口 —— 先看引擎日志里的死链/认领/会话回收）";
        }
        return "单次往返超过 " + timeoutMs + "ms 未收到响应（服务端没处理或没回包）";
    }

    private static void writeInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }

    private static int readInt(byte[] source, int offset) {
        return ((source[offset] & 0xFF) << 24) | ((source[offset + 1] & 0xFF) << 16)
                | ((source[offset + 2] & 0xFF) << 8) | (source[offset + 3] & 0xFF);
    }

    /**
     * 心跳请求体：{@code {"clientTimestamp":<毫秒>}}。
     * <p>
     * 字段名必须与引擎 {@code message.pingpong.Constant.JSON_KEY_CLIENT_TIMESTAMP} 一致 ——
     * 不一致时引擎照样回包（回的是空 JSON {@code {}}），基准会"看起来很成功"却什么都没测到，
     * 所以 {@link LoadMode#failureReason} 断言回包里确实有 {@code serverTimestamp}。
     */
    private static byte[] pingPayload(int payloadBytes) {
        String json = "{\"clientTimestamp\":" + (System.currentTimeMillis() % 1_000_000) + ".0}";
        byte[] base = json.getBytes(StandardCharsets.UTF_8);
        if (base.length >= payloadBytes) {
            return base;
        }
        // 用空格补齐到指定长度：引擎侧对 JSON 里多余的空格不敏感，但包体大小会影响吞吐。
        byte[] padded = new byte[payloadBytes];
        System.arraycopy(base, 0, padded, 0, base.length);
        for (int i = base.length; i < padded.length; i++) {
            padded[i] = ' ';
        }
        return padded;
    }

    /**
     * 泳道请求体：真 protobuf 字节（{@code BenchLaneRequest}）。
     * <p>
     * {@code value} 用连接序号做初值（不是常量）：这样"响应是针对<b>这一条</b>请求生成的"
     * 才断言得出来 —— 回常量或原样回显时，客户端把上一条的响应当成这一条的也看不出来。
     * 扩展侧回 {@code value + 1}（见 {@link OwnEngineLaneExtension}）。
     * <p>
     * 长度用 {@code filler} 字段凑：包体大小本身影响吞吐，所以 {@code --payload} 在两种模式下都生效。
     */
    private static byte[] lanePayload(int payloadBytes, int connIndex) {
        ProtobufMessage request = laneCodec.newRequest(OwnEngineLaneProtocol.CMD);
        request.putInt(OwnEngineLaneProtocol.FIELD_VALUE, connIndex + 1);
        request.putString(OwnEngineLaneProtocol.FIELD_FILLER,
                "x".repeat(Math.max(0, payloadBytes - LANE_PAYLOAD_BASE_BYTES)));
        return laneCodec.encode(request);
    }

    /** {@code lanePayload} 的固定字段占的字节数（用于算填充长度；多算少算只影响包体大小）。 */
    private static final int LANE_PAYLOAD_BASE_BYTES = 24;

    /** 失败原因进 TSV 前先去掉制表符与换行（否则汇总表的列会被撑坏）。 */
    private static String sanitize(String reason) {
        if (reason == null) {
            return "n/a";
        }
        return reason.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    /** 排障用的短预览：响应内容可能很长，日志里只留前 80 个字符。 */
    private static String preview(String text) {
        String oneLine = sanitize(text);
        return oneLine.length() <= 80 ? oneLine : oneLine.substring(0, 80) + "…";
    }

    /**
     * 写引擎的运行期配置（配置目录随结果一起留底）。
     * <p>
     * 四个关键点：① {@code handler.yaml} 把 {@code PING_PONG(3)} 的输入类型改成 JSON
     * （默认是 protobuf，那需要描述符产物），并显式写出 CmdPb(2)/ADMIN(1) 的输入类型；
     * ② 会话空闲时间放长，避免长跑时被空闲策略踢掉；③ 泳道模式额外写一份自建 proto 测试样例与
     * {@code extension.yaml}（按类名点名 {@link OwnEngineLaneExtension}）；
     * ④ <b>UDP 模式写两个端点</b>（TCP 可靠通道 + UDP 被测链路）与"测试登录"那套测试样例/扩展
     * （见 {@link OwnEngineClaimProtocol}）。
     *
     * @param port         UDP 模式的<b>被测</b>端口（UDP）；TCP 模式就是那个唯一的 TCP 端口
     * @param claimTcpPort UDP 模式的可靠通道端口（TCP）；TCP 模式传 -1（用不到）
     * @return proto 描述符/映射所在目录（有测试样例的模式是测试样例目录；心跳+TCP 模式是一个空目录 ——
     *         引擎要求"路径已配"，空目录满足这一点，只是没有任何消息可解析，心跳不碰 CmdPb）
     */
    private static Path writeEngineConfig(Path configDir, int port, int claimTcpPort, LoadMode mode,
                                          TransportKind transport, int inByteNumLimit, int claimTimeoutMs)
            throws IOException {
        Files.writeString(configDir.resolve("engine.yaml"), String.join("\n",
                "# 由 RunOwnEngineBaseline 生成（随结果留底，不要手改后不回写）",
                // UDP / KCP 模式下"默认 TCP 端点"不存在（配置点名了两个端点），tcpServerPort 只是
                // 一个不与它们冲突的占位值；写成可靠通道的端口便于人工核对。
                "tcpServerPort: " + (transport.usesClaim() ? claimTcpPort : port),
                "tcpInByteNumLimit: " + inByteNumLimit,
                "tcpMaxConnLimitPerIP: 1000000000",
                "tcpTotalMaxConnLimit: 1000000",
                "print:",
                "  output: false",
                "  pingPongOutput: false",
                "session:",
                "  validateTimeoutMS: 3600000",
                "  idleStartTimeS: 36000",
                "  idleEventPeriodMS: 600000",
                "  idleKickoutTimeS: 72000",
                ""));
        if (transport.usesClaim() || serverCompression.enabled()) {
            // 只有 UDP / KCP 才写这份文件：TCP 保持"不配 transportEngines → 单个 TCP 引擎用
            // tcpServerPort"这条历史路径（留底与旧运行同口径，可直接比）。
            // <b>例外：TCP + --server-compression=true</b> —— 压缩是【端点级】配置
            // （{@code transportEngines[].compression}），不配端点就没有地方写它。所以这一种组合
            // 也要显式写出一个 TCP 端点；此时 engine.yaml 的 tcpServerPort 不再被读取
            // （TransportManager 会告警，属于预期，端口号仍写同一个值便于人工核对）。
            //
            // 【为什么 UDP / KCP 模式有两个端点】（2026-10-16，D7；2026-10-17 扩到 KCP）
            // UDP 家族会话在引擎侧"未认领就什么都不通"（连心跳都被整包丢弃），而认领凭证必须由
            // **可靠通道**上的业务登录签发 —— 所以这里额外配一个 TCP 端点当那条可靠通道，
            // 顺带让基准开始模拟真实客户端的"两条通道同时存在"。
            // 两个端点不能配同一个端口号（TransportManager 会启动期报错），所以 TCP 用 claimTcpPort。
            List<String> endpointLines = new ArrayList<String>();
            endpointLines.add("# 链路种类由 --transport 决定（本文件随结果留底，读报告时先看它）");
            if (transport.usesClaim()) {
                endpointLines.add("# 第一个端点是【可靠通道】：基准靠它做一次测试登录，拿 UDP/KCP 认领凭证");
                endpointLines.add("# 第二个端点是【被测链路】：真正的压测流量走它");
            } else {
                endpointLines.add("# 只有一个端点（TCP）：--server-compression 是端点级配置，必须点名端点才能写它");
            }
            endpointLines.add("transportEngines:");
            endpointLines.add("  - className: \"" + TCPNettyEngine.class.getName() + "\"");
            endpointLines.add("    port: " + (transport.usesClaim() ? claimTcpPort : port));
            if (!transport.usesClaim()) {
                // TCP 的被测链路就是这个端点本身，压缩块直接挂在它下面。
                endpointLines.addAll(compressionYamlLines());
            }
            if (transport == TransportKind.KCP) {
                // 【多端点】每个端点 = 一条 DatagramChannel = 一个 EventLoop 线程（见类注释）。
                // 单端点的吞吐上限就是一个线程（实测 22~25k 往返/秒，与连接数无关），
                // 所以 --kcp-endpoints=N 是"用 N 个线程分担"的唯一配置级手段。
                for (int i = 0; i < endpointPorts.length; i++) {
                    endpointLines.add("  # 端点 " + (i + 1) + "/" + endpointPorts.length
                            + (endpointPorts.length > 1 ? "（多端点：每个端点独立 EventLoop 线程）" : ""));
                    endpointLines.add("  - className: \"" + KcpNettyEngine.class.getName() + "\"");
                    endpointLines.add("    port: " + endpointPorts[i]);
                    // 不写 kcp 块 = 引擎默认参数（mtu=1400 / interval=10 / fastResend=2 / nc=1），
                    // 与 KcpLink 用的 KcpParameters.from(null, ...) 完全一致。
                    endpointLines.add("    kcp:");
                    endpointLines.add("      # 与客户端同源（工具解析一次，两处共用）；改这里必须同步改客户端");
                    // 写【解析后的值】而不是"用户给的值"：留底目录要能自证"这一轮到底跑的是什么"，
                    // 而用户没给的那几项取的是默认值（不写出来就得去猜）。
                    endpointLines.add("      mtu: " + kcpParams.mtu());
                    endpointLines.add("      nodelay: " + kcpParams.nodelay());
                    endpointLines.add("      interval: " + kcpParams.interval());
                    endpointLines.add("      fastResend: " + kcpParams.fastResend());
                    if (claimTimeoutMs > 0) {
                        // 不写 = 引擎默认 5000。显式写出来是为了让留底里能看到"这轮的认领窗口是多少"
                        // （调参实验里它就是自变量，读报告的人不该去猜）。
                        endpointLines.add("      claimTimeoutMS: " + claimTimeoutMs);
                    }
                    if (kcpAead != null) {
                        // 密钥来自命令行；写进留底配置是为了“这份结果可复现”。
                        // 它只是压测用的临时 PSK，不要在生产配置里照抄。
                        endpointLines.add("      aead:");
                        endpointLines.add("        key: \"" + kcpAeadKeyHex + "\"");
                        endpointLines.add("        keyId: " + kcpAead.keyId());
                        if (kcpAeadPerSession) {
                            // 与客户端的 --kcp-aead-per-session=true 成对出现：一边没开，
                            // 现象都是"认领永远超时"（解不开对方的数据报）。
                            endpointLines.add("        # 每会话密钥：登录凭证经 HKDF-SHA256 派生，PSK 只作根");
                            endpointLines.add("        perSessionKeys: true");
                        }
                    }
                    // 压缩块挂【每个被测端点】上（多端点时每个端点都要开，否则分流到没开的
                    // 端点上的连接拿到的仍是明文 —— 现象是"一半连接有压缩收益、一半没有"）。
                    endpointLines.addAll(compressionYamlLines());
                }
            } else if (transport == TransportKind.UDP) {
                // 只有 UDP 才有这第二个端点。<b>不能写成裸 else</b>：TCP + 服务端压缩也会走到
                // 上面这段（为了写端点级的 compression），裸 else 会再塞一个 UDP 端点 ——
                // 两个端点同端口 → 引擎启动期报"transportEngines[1] 与 [0] 配了同一个端口"。
                endpointLines.add("  - className: \"" + UdpNettyEngine.class.getName() + "\"");
                endpointLines.add("    port: " + port);
                endpointLines.add("    udp:");
                // 显式写出来是为了让留底里能直接看到"这轮的数据报上限是多少"
                // （值等于自动值：4 + tcpInByteNumLimit）。
                endpointLines.add("      maxDatagramBytes: " + (4 + inByteNumLimit));
                if (claimTimeoutMs > 0) {
                    // 不写 = 引擎默认 5000。调参实验里它是自变量，必须进留底。
                    endpointLines.add("      claimTimeoutMS: " + claimTimeoutMs);
                }
                endpointLines.addAll(compressionYamlLines());
            }
            Files.writeString(configDir.resolve("transport.yaml"),
                    String.join("\n", endpointLines) + "\n");
        }
        Files.writeString(configDir.resolve("handler.yaml"), String.join("\n",
                "# PING_PONG(3) 用 JSON 输入：requestMsgInputType=0 是 protobuf，非 0 即 JSON",
                "# ADMIN(1) 只能是 0：它的 JSON 转换器是 unSupportConverter（admin 载荷没有 JSON 形态）",
                "# CmdPb(2) 用 protobuf 输入：泳道模式与测试登录的载荷都是真 protobuf 字节",
                "messageHandlerFactory:",
                "  handlers:",
                "    - type: 1",
                "      requestMsgInputType: 0",
                "    - type: 2",
                "      requestMsgInputType: 0",
                "    - type: 3",
                "      requestMsgInputType: 1",
                ""));

        Path protoDir = configDir.resolve("proto");
        Files.createDirectories(protoDir);
        List<String> extensionClasses = new ArrayList<>();
        if (mode == LoadMode.LANE) {
            // 泳道模式：自建测试样例 + 按类名点名扩展。心跳模式不写泳道扩展 —— 那份配置里没有泳道
            // 监听器，也就不会有人以为"心跳也走业务分发"。
            OwnEngineLaneProtocol.writeFixture(protoDir);
            extensionClasses.add(OwnEngineLaneExtension.class.getName());
        }
        if (transport.usesClaim()) {
            // UDP / KCP 模式必须有"测试登录"这条可靠通道：测试样例与扩展与泳道那套并列
            // （不同 cmd、不同包名，可以同时加载）。
            OwnEngineClaimProtocol.writeFixture(protoDir);
            extensionClasses.add(OwnEngineClaimExtension.class.getName());
        }
        if (mode == LoadMode.BROADCAST) {
            // 广播模式：服务端按帧率推帧的那套测试样例与扩展（推帧、订阅、补帧）。
            OwnEngineBroadcastProtocol.writeFixture(protoDir);
            extensionClasses.add(OwnEngineBroadcastExtension.class.getName());
        }
        if (!extensionClasses.isEmpty()) {
            // 只按类名点名：ExtensionManager 反射创建（构造签名 (int id)）。
            StringBuilder yaml = new StringBuilder();
            yaml.append("# 基准用的扩展：类名由 ExtensionManager 反射创建（构造签名 (int id)）").append('\n');
            yaml.append("extensionFactory:").append('\n');
            yaml.append("  extensions:").append('\n');
            for (int i = 0; i < extensionClasses.size(); i++) {
                yaml.append("    - id: ").append(i + 1).append('\n');
                yaml.append("      className: \"").append(extensionClasses.get(i)).append('"').append('\n');
            }
            Files.writeString(configDir.resolve("extension.yaml"), yaml.toString());
        }
        return protoDir;
    }

    /**
     * 端点级 {@code compression} 段的 YAML 行（缩进 4 空格，挂在 {@code transportEngines[]} 的某项下）。
     *
     * <p>
     * <b>关闭时不写这一段</b>（而不是写 {@code enabled: false}）：不写 = 端点 {@code compression} 为
     * {@code null} = 不压，与改造前的配置逐字节一致 —— 留底里的旧配置与新配置因此可以直接 diff，
     * 看得出"这一轮到底有没有开压缩"。
     *
     * <p>
     * 打开时写的是<b>解析后的值</b>（用户没给的取 {@link CompressionConfig} 的默认值）：
     * 留底目录要能自证"这一轮跑的到底是什么参数"，让人不必去翻命令行。
     */
    private static List<String> compressionYamlLines() {
        if (!serverCompression.enabled()) {
            return List.of();
        }
        return List.of(
                "    compression:",
                "      # 出站压缩：只压「客户端发过 103」的会话的响应（响应跟随请求）",
                "      enabled: true",
                "      level: " + serverCompression.level(),
                "      minBodyBytes: " + serverCompression.minBodyBytes(),
                "      maxCompressBytes: " + serverCompression.maxCompressBytes());
    }

    /**
     * 引擎只从系统属性读配置路径与 proto 路径（见 EngineConfig / SystemPropertyKeys）。
     *
     * @param protoDir proto 描述符/映射目录；心跳模式传的是空目录（CmdPb 处理器启动期会读它，
     *                 实测空目录不抛），泳道模式传的是自建测试样例目录
     */
    private static void applyEngineSystemProperties(Path configDir, Path protoDir, LoadMode mode) {
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, configDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                configDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());
        if (mode == LoadMode.LANE) {
            Report.line("泳道夹具目录：" + protoDir.toAbsolutePath()
                    + "（引擎与压测端读同一份；内容随结果一起留底）");
        }
    }

    /** 引擎只从系统属性读配置路径与 proto 路径（见 EngineConfig / SystemPropertyKeys）。 */
    private static void applyEngineSystemProperties(Path configDir) {
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, configDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                configDir.resolve("workspace.yaml").toString());
    }

    /**
     * 处理 {@code --transport-impl=auto|nio|epoll}：把选择写进引擎读的系统属性。
     * <p>
     * <b>为什么需要这个开关</b>：要回答"epoll 比 NIO 快多少"，必须<b>同一内核、同一网络栈</b>下
     * 只换实现。2026-10-27 实测踩到反例：拿 Windows/NIO 的 35 197 往返/秒 与 WSL2/epoll 的
     * 27 161 相减，得到的"epoll 更慢"完全是虚拟化网络栈的差别 —— 那组数字不能相减
     * （见 {@code platform-results/2026-10-27_wsl-epoll-correctness/}）。有了这个开关就能在同一台 Linux 上跑两遍。
     * <p>
     * <b>外部模式直接拒绝</b>：实现由<b>对方那个引擎</b>决定，本工具改不了它。
     * 静默接受会让「我这次是 epoll 档」变成一句假前提 —— 与 {@code --claim-port} 同一条判据。
     * <p>
     * 取值不合法时不在这里报（交给引擎的 {@code TransportEventLoopGroups} 抛，报错里有完整说明）；
     * 但空值/只写空格要在这里挡住，否则 {@code System.setProperty} 会写进一个空白值。
     */
    private static void applyTransportImpl(Map<String, String> options, EngineLocation location) {
        if (!options.containsKey("transport-impl")) {
            return;
        }
        String raw = options.get("transport-impl");
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException("--transport-impl 需要一个值：auto / nio / epoll");
        }
        if (location == EngineLocation.EXTERNAL) {
            throw new IllegalArgumentException("--transport-impl 只对 --engine=in-process 有意义："
                    + "外部模式下引擎在别处跑着，它的传输实现由它自己的 JVM 决定（本工具改不了），"
                    + "接受这个参数会让「这次是 epoll 档」变成一句假前提。"
                    + "要在外部模式比 epoll/NIO，请在<b>被测端</b>的启动命令行上设 "
                    + SystemPropertyKeys.TRANSPORT_IMPL + "。");
        }
        System.setProperty(SystemPropertyKeys.TRANSPORT_IMPL, raw.trim());
    }

    private static String conclusion(LoadMode mode, EngineLocation location, TransportKind transport,
                                     List<String> notes) {
        if (mode == LoadMode.BROADCAST) {
            return broadcastConclusion(location, notes);
        }
        return String.join("\n",
                "本次给出的是自有引擎「" + mode.description + "」在「" + transport.description
                        + "」链路上的端到端基准，每个连接档位每次重复一行（windows.tsv）。",
                "被测端位置：" + location.id + "（" + location.description + "）"
                        + (location == EngineLocation.EXTERNAL
                                ? " —— 数字不含「压测端与被测端共享 CPU」这一条前提，"
                                        + "但也读不到引擎内部计数（sessions/closed 记 -1）"
                                : " —— 压测端与被测端同进程，两者共享 CPU"),
                "",
                "结论要点：",
                "- 先看离散度，再看差异：同一档位重复之间的极差（摘要里的百分数）就是这台机器能分辨的",
                "  最小差异。两个配置的差异小于它，就不能说「改参数有效」—— 只能说「这次运气不同」。",
                "- 数字随连接数变化的形状比单点更重要：先看吞吐是否随连接数上升而饱和，再看 RTT p99 是否同时抬头。",
                "- 若某档位 errors>0，该档位的吞吐不可作为承载量（失败会被算成「没完成」，吞吐被低估）；",
                "  失败首例原因写在 windows.tsv 的 note 列里，先看它再怀疑容量。",
                transport == TransportKind.UDP
                        ? "- 【本行只对 UDP 成立】errors 是丢包计数：单次往返超时记一次失败后【继续压】"
                                + "（裸 UDP 无重传，丢包是链路特性）。所以 errors>0 在 UDP 上不代表"
                                + "「服务端有故障」，而代表「链路丢了这么多包」；回环上它应当是 0。"
                        : transport == TransportKind.KCP
                                ? "- 【本行只对 KCP 成立】errors 是故障计数：KCP 会重传，单次往返超时"
                                        + "意味着「重传也救不回来」（一次失败即结束该连接的窗口）。"
                                        + "所以 errors>0 要按故障查（死链 / 认领 / 会话回收），"
                                        + "而不是当成丢包计数。"
                                : "- 【本行只对 TCP 成立】errors 是故障计数：一次超时/断连即结束该连接的窗口。",
                "- 【--loss 的读法】若本轮经过丢包代理，数字里多了「代理一跳」："
                        + "与【直连档】的差异 = 代理自身开销，与【--loss=0 档】的差异 = 丢包的影响。"
                        + "两个差异要分开看，否则会把「多一跳」读成「丢包很贵」。",
                transport == TransportKind.UDP
                        ? "- UDP 与 TCP / KCP 的数字只比【吞吐】与【RTT】：三者的 errors 定义不同、"
                                + "重传行为不同（内核替 TCP 重传，KCP 自己重传，UDP 不重传），混比会得出错误结论。"
                        : transport == TransportKind.KCP
                                ? "- KCP 与 TCP / UDP 的数字只比【吞吐】与【RTT】：KCP 的 p99 里含"
                                        + "「重传 + 补发排队」（丢包时约多一个 RTT），而 UDP 的丢包"
                                        + "直接变成永久丢帧 —— 两者不是同一件事。"
                                : "- TCP 与 UDP / KCP 的数字只比【吞吐】与【RTT】（errors 定义不同，见上）。",
                "- 泳道读数（laneRejected / laneDenied）只在 mode=lane 时有意义：",
                "  laneRejected>0 说明有请求因邮箱满被拒（有请求既不处理也不回包），laneDenied>0 说明模块额度不够；",
                "  两个都为 0 而吞吐已到平台期，瓶颈不在这两处，先看 CPU 与下游。",
                location == EngineLocation.EXTERNAL
                        ? "- 引擎在进程外：sessions/closed 记 -1、泳道读数标「不可得」——那是「没采集」，"
                                + "不是「没有」（别把 -1 读成 0）。"
                        : "- 引擎侧 sessions/closedSessions 用于交叉验证：closedSessions 应远小于 conns×往返数。",
                "",
                "各档位摘要（吞吐中位 + 极差）：",
                String.join("\n", notes));
    }

    /**
     * 广播模式的结论（口径与串行模式完全不同，所以单独一份而不是在 {@link #conclusion} 里加分支）。
     *
     * <p>
     * <b>为什么必须单独写</b>：{@code windows.tsv} 的判据是"吞吐是否随连接数饱和、errors 是否为 0"，
     * 而广播的帧率<b>由服务端定时器决定</b>——"帧/秒 上不去"通常不是容量问题，
     * 而是"帧率 × 连接数"这个理论上限就在那里。把两者写入同一段结论，读的人必然误判。
     */
    private static String broadcastConclusion(EngineLocation location, List<String> notes) {
        return String.join("\n",
                "本次给出的是自有引擎在「裸 UDP」链路上的【广播】端到端基准：服务端按固定帧率推帧、"
                        + "客户端只收不发（订阅与补帧除外）。每个连接档位每次重复一行（broadcast.tsv）。",
                "被测端位置：" + location.id + "（" + location.description + "）"
                        + (location == EngineLocation.EXTERNAL
                                ? " —— 压测端与被测端不共享 JVM；帧延迟仍可比【前提是同机】（时钟同源）"
                                : " —— 压测端与被测端同进程，两者共享 CPU"),
                "",
                "读法（四条，缺一条就会读错）：",
                "- 【帧/秒 ≠ 容量】理论上限 = 帧率 × 连接数。帧/秒 贴着这个数说明服务端跟得上；"
                        + "明显低于它，才是「服务端或链路跟不上了」。先算上限再下结论。",
                "- 【丢帧率才是主指标】lostPercent = 丢的 / (收到的 + 丢的)，由帧序号缺口判定 ——"
                        + "与「等了多久没来」无关，所以「服务端卡了一下」不会被算成丢帧（那是 stalls）。",
                "- 【帧延迟是单向延迟】用帧体里的 sentAtNanos 算 now - sentAt，不是 RTT。"
                        + "它包含服务端排队 + 网络 + 客户端收包；跨机器时两端时钟不同源，这一列不可比。",
                "- 【两种语义不能混比】state（最新优先、不补帧）与 frame（可靠有序、补帧）测的是两件事："
                        + "前者的 lostPercent 是「用新状态覆盖」的代价，后者的 nacks/recovered 是"
                        + "「自己实现可靠有序」的代价。要比「可靠值多少钱」，同一机器同档位各跑一次。",
                "",
                "各档位摘要（帧率中位 + 丢帧率 + 补帧）：",
                String.join("\n", notes));
    }

    /**
     * 跨运行汇总表 {@code windows-history.tsv} 是<b>追加</b>写的、表头只在首次创建时写一次 ——
     * 所以本工具改了列（例如 2026-10-12 加 {@code repeat}）之后，旧行与新行会<b>列数不同</b>，
     * 用表格工具打开必然错列，而且<b>不会报错</b>。
     * <p>
     * 这里把它变成可见的：表头与本次不一致时打一条 WARN 并给出处置建议。
     * 不自动迁移/删文件 —— 那是"改历史留底"，必须由人决定（先改名归档再重跑即可）。
     */
    private static void warnIfHistorySchemaChanged(Path resultsRoot) throws Exception {
        warnIfHistorySchemaChanged(resultsRoot, "windows", WINDOW_HEADER);
        warnIfHistorySchemaChanged(resultsRoot, "broadcast", BROADCAST_HEADER);
    }

    /**
     * 同一条判据的表级实现：{@code <table>-history.tsv} 的表头与本次不一致时告警。
     * <p>
     * 两张表各查一次：{@code windows-history.tsv} 与 {@code broadcast-history.tsv} 的列集合不同，
     * 只查其中一张会让另一张的"列数漂移"重新变成静默问题。
     */
    private static void warnIfHistorySchemaChanged(Path resultsRoot, String table, String header)
            throws Exception {
        Path history = resultsRoot.resolve(table + "-history.tsv");
        if (!Files.isRegularFile(history)) {
            return;
        }
        List<String> lines = Files.readAllLines(history, StandardCharsets.UTF_8);
        if (lines.isEmpty()) {
            return;
        }
        String existingHeader = lines.get(0).trim();
        if (!existingHeader.equals(header)) {
            Report.line("[WARN] " + history.getFileName() + " 的表头与本次不一致（列数 "
                    + existingHeader.split("\t").length + " → " + header.split("\t").length
                    + "）：本次仍会追加，但该文件会混着两种列数，表格工具里会错列。"
                    + "建议把旧文件改名归档（例如 " + table + "-history-<日期>-旧表头.tsv）后再重跑。");
            Report.line("       旧表头：" + existingHeader);
        }
    }

    /**
     * 挑一个空闲端口。
     * <p>
     * <b>按链路选探测方式</b>：TCP 与 UDP 的端口空间<b>是独立的</b>，用 {@code ServerSocket(0)}
     * 挑出来的端口可能已经被别的进程当 UDP 端口占着 —— 那时引擎 bind 失败、整个运行没有数字，
     * 而报错指向 bind（看不出是"探测方式选错了"）。
     */
    private static int freePort(TransportKind transport) throws IOException {
        if (transport.isDatagram()) {
            try (DatagramSocket probe = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
                return probe.getLocalPort();
            }
        }
        try (ServerSocket probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    /** {@code part/total} 的百分比文本；{@code total == 0} 时返回 {@code "n/a"}（别写成 0.0%）。 */
    private static String percentOf(long part, long total) {
        if (total <= 0) {
            return "n/a";
        }
        return format(part * 100.0 / total) + "%";
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> options = new LinkedHashMap<>();
        for (String arg : args) {
            if (!arg.startsWith("--")) {
                throw new IllegalArgumentException("参数必须以 --key=value 形式给出，收到：" + arg);
            }
            int eq = arg.indexOf('=');
            if (eq < 0) {
                throw new IllegalArgumentException("参数缺少 '='：" + arg);
            }
            options.put(arg.substring(2, eq), arg.substring(eq + 1));
        }
        return options;
    }

    private static int intOf(Map<String, String> options, String key, int defaultValue) {
        String raw = options.get(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("参数 --" + key + " 不是整数：" + raw, e);
        }
    }

    /**
     * 读一个布尔开关（本工具的参数一律 {@code --key=value}，所以开关也要写成
     * {@code --key=true}，不能只写 {@code --key}）。
     * <p>
     * <b>为什么非法值要报错而不是当 false</b>：{@code --kcp-aead-per-session=yes} 被当成
     * "关"的话，这一轮跑的是全局 PSK，而报告里不会有任何提示 —— 一条"我以为在测每会话密钥"
     * 的假前提就是这样产生的。
     */
    private static boolean booleanOf(Map<String, String> options, String key, boolean defaultValue) {
        String raw = options.get(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String value = raw.trim();
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException("参数 --" + key + " 只接受 true/false，收到：" + raw);
    }

    private static int[] intList(Map<String, String> options, String key, int[] defaultValue) {
        String raw = options.get(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String[] parts = raw.split(",");
        int[] values = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            values[i] = Integer.parseInt(parts[i].trim());
        }
        return values;
    }

    /**
     * 找本模块目录（结果要落在<b>本副本</b>的 {@code platform-results/} 下）。
     * <p>
     * <b>不要用 {@code RunFleetAgainstStub.locateModuleDir()}</b>：它按字面量 {@code 原版压测工具}
     * 往上找，会命中别人的模块目录，于是结果被写到别的模块去。
     * 这里按"包路径 + 目录名"两重判据找自有副本。
     */
    private static Path locateModuleDir() {
        Path current = Path.of("").toAbsolutePath();
        for (Path cursor = current; cursor != null; cursor = cursor.getParent()) {
            Path candidate = cursor.resolve("windowbench");
            if (Files.isDirectory(candidate.resolve("src/main/java/com/zyd/game/windowbench"))) {
                return candidate;
            }
            if (Files.isDirectory(cursor.resolve("src/main/java/com/zyd/game/windowbench"))) {
                return cursor;
            }
        }
        throw new IllegalStateException("找不到 windowbench 模块目录，起点：" + current);
    }
}