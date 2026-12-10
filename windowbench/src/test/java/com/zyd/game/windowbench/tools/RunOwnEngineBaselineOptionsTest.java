package com.zyd.game.windowbench.tools;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.zyd.game.engine.transport.compression.CompressionConfig;
import com.zyd.game.windowbench.client.MessageCodec;

/**
 * {@code RunOwnEngineBaseline} 的<b>参数校验</b>：{@code --engine} / {@code --port} /
 * {@code --transport} / {@code --payload} 配错时必须在<b>动任何东西之前</b>失败，并说清该怎么改。
 *
 * <p>
 * <b>为什么单独有这一条</b>：{@code --engine=external} 是本工具第一次把"被测端"变成外部依赖
 * （见 {@code RunOwnEngineBaseline} 的类注释）。它有两种典型误用，而两种都会让整轮跑出
 * 一份"看起来正常、实际没有前提"的留底：
 * <ul>
 * <li>把 {@code --engine} 写成别的值（例如 {@code remote} / {@code out-process}）——
 *     静默当成默认值就等于"你以为在测外部引擎，实际测的是进程内那一个"；</li>
 * <li>{@code --engine=external} 但忘了 {@code --port} —— 外部模式下本工具不启动引擎、
 *     也就无法替你挑端口，连"连哪去"都不知道。</li>
 * </ul>
 * 两条都在解析阶段抛 {@link IllegalArgumentException}（早于创建结果目录、早于起引擎），
 * 所以本用例可以放心地直接调 {@code main}：**在正确实现下**它不会留下任何东西。
 * <b>做注入实验时是例外</b>：把某条校验删掉之后 {@code main} 会继续往下跑并写出一个
 * results 目录（实测踩到），验证完要把它和 {@code windows-history.tsv} 里那一行一起删掉。
 *
 * <p>
 * <b>2026-10-15 加 {@code --transport} 与 {@code --payload} 两条</b>，理由是同一类：
 * 两者配错都<b>不会报错</b>，只会让数字失去意义 ——
 * {@code --transport=quic} 静默当 TCP 等于"你以为在测 UDP"；
 * {@code --payload} 过大则帧长超过引擎的 {@code tcpInByteNumLimit}，引擎直接拒收
 * （TCP 断连 / UDP 每个数据报都被丢弃），客户端只看到超时，留底里是一堆没有响应原因的失败。
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：把 {@code EngineLocation.of} 的兜底改成"未知值 → 默认 IN_PROCESS"
 * → 第 1 条失败；把"external 必须给 --port"那段校验删掉 → 第 2 条失败；
 * 把 {@code TransportKind.of} 的兜底改成"未知值 → TCP" → 第 3 条失败；
 * 把 {@code --payload} 上限校验删掉 → 第 4 条失败（那一轮会真的跑起来、写出一份失败留底）；
 * 把"external + udp 必须给 --claim-port"那段校验删掉 → 第 5 条失败
 * （注入后 {@code main} 会<b>继续往下跑</b>并写出一个 results 目录 —— 那是注入实验的副产物，
 * 验证完应连同 {@code windows-history.tsv} 里那一行一起删掉）。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；反射调用 {@code main} 只为拿异常，不启动任何线程。
 * <p>
 * <b>2026-12-10 扩到帧压缩（T1）</b>：除了五条新的参数校验（广播 + 客户端压缩 / 负数阈值 /
 * 服务端参数给了却没开开关 / 广播 + 服务端压缩 / 越界 level），还加了三条<b>行为</b>用例 ——
 * 它们调的是 {@code RunOwnEngineBaseline} 的私有静态实现（{@code compressIfEnabled} /
 * {@code compressionYamlLines} / {@code parseBody}，见文末的反射辅助）：
 * <ul>
 * <li>认领帧在压缩开关打开时<b>仍必须原样发出</b>（引擎在拆帧前按 22 字节形状校验它，
 *     压成 103 会变成"认领永远超时"）；</li>
 * <li>压缩关闭时 {@code transport.yaml} <b>不写</b> {@code compression} 段（旧配置才能直接 diff）；</li>
 * <li>{@code parseBody} 必须<b>先解包再校验类型</b>（服务端开压缩时响应是 103）。</li>
 * </ul>
 * 这三条与压缩参数校验一起构成"灰度三组对照"的工具侧保证。它们只改静态字段并在
 * {@code finally} 里还原，不起引擎；其中三条会写 {@code transport.yaml}，写到 JUnit 的
 * {@link TemporaryFolder} 里（用完即删，不碰仓库）。
 */
public class RunOwnEngineBaselineOptionsTest {

    /** 写 {@code engine-config/} 用：配置写盘不留垃圾，也不与别的用例抢目录。 */
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    /** 未知的 {@code --engine} 值：必须报错，不能静默当成默认值。 */
    @Test
    public void unknownEngineValueIsRejected() {
        IllegalArgumentException failure = failureOf("--engine=remote");

        assertTrue("失败信息必须列出可选值（in-process / external），实际：" + failure.getMessage(),
                failure.getMessage().contains("in-process") && failure.getMessage().contains("external"));
        assertTrue("失败信息必须带上收到的值，实际：" + failure.getMessage(),
                failure.getMessage().contains("remote"));
    }

    /** {@code --engine=external} 必须显式给端口：外部模式下本工具不启动引擎，挑不了端口。 */
    @Test
    public void externalEngineWithoutPortIsRejected() {
        IllegalArgumentException failure = failureOf("--engine=external");

        assertTrue("失败信息必须说明「外部模式必须给 --port」的原因，实际：" + failure.getMessage(),
                failure.getMessage().contains("--port"));
        assertTrue("失败信息要指出「本工具不启动引擎」这个前提，实际：" + failure.getMessage(),
                failure.getMessage().contains("不启动引擎"));
    }

    /** 未知的 {@code --transport} 值：必须报错，不能静默当成 TCP（那会让"测 UDP"变成"测 TCP"）。 */
    @Test
    public void unknownTransportValueIsRejected() {
        // 用 quic（而不是 kcp）当"未知值"：kcp 自 2026-10-17 起是合法取值，
        // 拿它当反例会让这条用例在"KCP 接线"之后变成假通过/假失败。
        IllegalArgumentException failure = failureOf("--transport=quic");

        assertTrue("失败信息必须列出可选值（tcp / udp / kcp），实际：" + failure.getMessage(),
                failure.getMessage().contains("tcp") && failure.getMessage().contains("udp")
                        && failure.getMessage().contains("kcp"));
        assertTrue("失败信息必须带上收到的值，实际：" + failure.getMessage(),
                failure.getMessage().contains("quic"));
    }

    /**
     * <b>{@code --transport=kcp --engine=external} 同样必须给 {@code --claim-port}</b>。
     * <p>
     * 这条同时是"KCP 真的被当成 UDP 家族成员"的证据：它走到了认领端口校验，
     * 而不是在 {@code --transport} 解析处被拒。
     */
    @Test
    public void externalKcpWithoutClaimPortIsRejected() {
        IllegalArgumentException failure = failureOf(
                "--engine=external", "--transport=kcp", "--port=61234");

        assertTrue("失败信息必须点名 --claim-port，实际：" + failure.getMessage(),
                failure.getMessage().contains("--claim-port"));
        assertTrue("失败信息要说明 KCP 也要走可靠通道认领，实际：" + failure.getMessage(),
                failure.getMessage().contains("可靠通道"));
    }

    /**
     * {@code --payload} 大到帧长会超过引擎的 {@code tcpInByteNumLimit} 时必须早失败。
     * <p>
     * 真跑起来的现象是"引擎拒收"（TCP 断连 / UDP 每个数据报都被丢弃），客户端只看到超时 ——
     * 留底里是一堆没有响应原因的失败，读的人会先去怀疑容量。
     */
    @Test
    public void payloadLargerThanTheEngineFrameLimitIsRejected() {
        IllegalArgumentException failure = failureOf("--payload=100000");

        assertTrue("失败信息必须指出是帧长上限的问题（含键名 tcpInByteNumLimit），实际："
                + failure.getMessage(), failure.getMessage().contains("tcpInByteNumLimit"));
        assertTrue("失败信息必须给出可行的上限（指路），实际：" + failure.getMessage(),
                failure.getMessage().contains("以下"));
    }

    /**
     * <b>{@code --transport=udp --engine=external} 必须显式给 {@code --claim-port}</b>。
     * <p>
     * <b>为什么这条必须早失败</b>（2026-10-19 实测过"跑通了"的正面路径）：
     * UDP 会话在引擎侧"未认领就什么都不通"，而凭证必须由<b>可靠通道（TCP）</b>上的业务登录签发 ——
     * 所以外部模式必须知道引擎那个 TCP 端口。引擎已经在别处跑着，本工具<b>挑不了</b>它，
     * 于是缺了它只有两种可能：静默跳过认领（所有请求都超时，却看不出原因），
     * 或者瞎猜一个端口（连不上，报错指向网络）。两种都会产出一份"看起来跑完了"的留底。
     */
    @Test
    public void externalUdpWithoutClaimPortIsRejected() {
        IllegalArgumentException failure = failureOf(
                "--engine=external", "--transport=udp", "--port=61234");

        assertTrue("失败信息必须点名 --claim-port，实际：" + failure.getMessage(),
                failure.getMessage().contains("--claim-port"));
        assertTrue("失败信息要说明为什么需要它（UDP 认领要走可靠通道），实际：" + failure.getMessage(),
                failure.getMessage().contains("可靠通道"));
        assertTrue("失败信息要指出「引擎已经在别处跑着、本工具挑不了端口」，实际：" + failure.getMessage(),
                failure.getMessage().contains("挑不了"));
    }

    /**
     * {@code --claim-port} 只对 {@code --transport=udp} 有意义。
     * <p>
     * <b>为什么要拒绝而不是忽略</b>：TCP 链路的登录就走被测的那条连接，第二个端口根本用不上 ——
     * 静默忽略会让"我以为登录走的是 1234"变成一条假前提，而留底里看不出它没生效。
     */
    @Test
    public void claimPortWithoutUdpTransportIsRejected() {
        IllegalArgumentException failure = failureOf("--transport=tcp", "--claim-port=1234");

        assertTrue("失败信息必须指出 --claim-port 只对 --transport=udp 有意义，实际："
                + failure.getMessage(), failure.getMessage().contains("--claim-port"));
        assertTrue("失败信息必须提到它只对 udp 有意义，实际：" + failure.getMessage(),
                failure.getMessage().contains("udp"));
    }

    /** 负数的 {@code --claim-port} 是参数错误（不是"用默认值"）。 */
    @Test
    public void negativeClaimPortIsRejected() {
        IllegalArgumentException failure = failureOf("--transport=udp", "--claim-port=-5");

        assertTrue("失败信息必须指出端口不能为负，实际：" + failure.getMessage(),
                failure.getMessage().contains("--claim-port") || failure.getMessage().contains("不能为负"));
    }

    /**
     * {@code --mode=broadcast} 只支持 UDP 家族（{@code udp} / {@code kcp}）。
     * <p>
     * <b>为什么必须拒绝而不是"照样跑"</b>：广播模型的前提是"帧会丢"（丢了由下一帧覆盖，或补发）。
     * TCP 的内核重传让丢帧恒为 0 —— 那时两种语义测出来一模一样，对比就失去意义，
     * 而报告里看起来完全正常（帧率、延迟都有数）。
     */
    @Test
    public void broadcastOverTcpIsRejected() {
        IllegalArgumentException failure = failureOf("--mode=broadcast");

        assertTrue("失败信息必须指出 broadcast 只支持 udp / kcp，实际：" + failure.getMessage(),
                failure.getMessage().contains("broadcast") && failure.getMessage().contains("udp")
                        && failure.getMessage().contains("kcp"));
        assertTrue("失败信息要说明原因（TCP 上丢帧不可能），实际：" + failure.getMessage(),
                failure.getMessage().contains("TCP") || failure.getMessage().contains("重传"));
    }

    /** {@code --semantics} 只对 {@code --mode=broadcast} 有意义：别的模式静默忽略会让参数变成假前提。 */
    @Test
    public void semanticsWithoutBroadcastIsRejected() {
        IllegalArgumentException failure = failureOf("--mode=pingpong", "--semantics=frame");

        assertTrue("失败信息必须指出 --semantics 只对 broadcast 有意义，实际：" + failure.getMessage(),
                failure.getMessage().contains("--semantics")
                        && failure.getMessage().contains("broadcast"));
    }

    /** {@code --frame-rate} 同上；且取值必须落在 1..1000（帧率是负载的定义，不是"越大越好"）。 */
    @Test
    public void frameRateOutsideTheSupportedRangeIsRejected() {
        IllegalArgumentException failure = failureOf("--mode=broadcast", "--transport=udp",
                "--frame-rate=0");
        assertTrue("失败信息必须点名 --frame-rate 与取值范围，实际：" + failure.getMessage(),
                failure.getMessage().contains("--frame-rate")
                        && failure.getMessage().contains("1..1000"));

        IllegalArgumentException tooFast = failureOf("--mode=broadcast", "--transport=udp",
                "--frame-rate=5000");
        assertTrue("超出上限同样必须拒绝，实际：" + tooFast.getMessage(),
                tooFast.getMessage().contains("--frame-rate"));
    }

    /** 未知的 {@code --semantics} 取值必须抛并列出可选值（不静默回落成 state）。 */
    @Test
    public void unknownSemanticsValueIsRejected() {
        IllegalArgumentException failure = failureOf("--mode=broadcast", "--transport=udp",
                "--semantics=reliable");

        assertTrue("失败信息必须列出可选值（state / frame），实际：" + failure.getMessage(),
                failure.getMessage().contains("state") && failure.getMessage().contains("frame"));
        assertTrue("失败信息必须带上收到的值，实际：" + failure.getMessage(),
                failure.getMessage().contains("reliable"));
    }

    /**
     * <b>AEAD 的 key 只对 {@code --transport=kcp} 有意义</b>（2026-10-17）。
     * <p>
     * 静默忽略会让“我以为在测加密链路”变成一条假前提；而 AEAD 是 KCP 数据报的加密层，
     * TCP 有 TLS、裸 UDP 没有可靠层，都不该接受这个参数。
     */
    @Test
    public void aeadKeyWithoutKcpTransportIsRejected() {
        IllegalArgumentException failure = failureOf("--transport=udp",
                "--kcp-aead-key=000102030405060708090a0b0c0d0e0f"
                        + "101112131415161718191a1b1c1d1e1f");

        assertTrue("失败信息必须指出它只对 --transport=kcp 有意义，实际：" + failure.getMessage(),
                failure.getMessage().contains("--transport=kcp"));
    }

    /** 非法 hex 的 AEAD key 必须早失败（配了加密就必须生效，不能静默退回明文）。 */
    @Test
    public void invalidAeadKeyIsRejected() {
        IllegalArgumentException failure = failureOf("--transport=kcp", "--kcp-aead-key=not-hex");

        assertTrue("失败信息必须点名 kcp.aead.key，实际：" + failure.getMessage(),
                failure.getMessage().contains("kcp.aead.key"));
    }

    /** 只给 keyId 不给 key：等于“想加密但没给钥匙”，必须早失败。 */
    @Test
    public void aeadKeyIdWithoutKeyIsRejected() {
        IllegalArgumentException failure = failureOf("--transport=kcp", "--kcp-aead-key-id=7");

        assertTrue("失败信息必须点名 --kcp-aead-key，实际：" + failure.getMessage(),
                failure.getMessage().contains("--kcp-aead-key"));
    }

    /**
     * <b>认领窗口只对 UDP/KCP 有意义</b>（2026-10-20）。
     * <p>
     * TCP 的会话由连接本身标识，没有"认领"这个动作，引擎也没有 {@code tcp.claimTimeoutMS}。
     * 静默忽略会让"我以为调过认领窗口"变成假前提 —— 而这正是调参实验里最容易读错的变量。
     */
    @Test
    public void claimTimeoutWithoutDatagramTransportIsRejected() {
        IllegalArgumentException failure = failureOf("--transport=tcp", "--claim-timeout-ms=15000");

        assertTrue("失败信息必须指出它只对 udp / kcp 有意义，实际：" + failure.getMessage(),
                failure.getMessage().contains("udp") && failure.getMessage().contains("kcp"));
    }

    /** 认领窗口必须为正：非正数在引擎侧也会启动期失败（那里不肯静默按默认值跑）。 */
    @Test
    public void nonPositiveClaimTimeoutIsRejected() {
        IllegalArgumentException failure = failureOf("--transport=udp", "--claim-timeout-ms=0");

        assertTrue("失败信息必须指出必须为正数，实际：" + failure.getMessage(),
                failure.getMessage().contains("必须为正数"));
    }

    /**
     * <b>KCP 参数只对 {@code --transport=kcp} 有意义</b>（2026-10-20）。
     * <p>
     * 静默忽略会让"我以为在测调过的参数"变成假前提 —— 而这类假前提在数字上完全看不出来
     * （默认值跑出来的吞吐同样"正常"）。
     */
    @Test
    public void kcpParametersWithoutKcpTransportAreRejected() {
        IllegalArgumentException failure = failureOf("--transport=udp", "--kcp-interval=50");

        assertTrue("失败信息必须点名 --transport=kcp，实际：" + failure.getMessage(),
                failure.getMessage().contains("--transport=kcp"));
    }

    /**
     * <b>越界的 KCP 参数必须早失败，并点名是哪个键</b>（2026-10-20）。
     * <p>
     * 复用引擎侧 {@code KcpParameters.from} 的校验：{@code mtu} 允许 [50,1500]，
     * 这里给 10 应当被拒且消息里出现 {@code kcp.mtu}（而不是"引擎启动失败"）。
     */
    @Test
    public void outOfRangeKcpMtuIsRejectedBeforeStartingTheEngine() {
        IllegalArgumentException failure = failureOf("--transport=kcp", "--kcp-mtu=10");

        assertTrue("失败信息必须点名 kcp.mtu，实际：" + failure.getMessage(),
                failure.getMessage().contains("kcp.mtu"));
    }

    /**
     * <b>在途条数（流水线）只对可靠有序链路有意义</b>（2026-10-20）。
     * <p>
     * 配对靠"响应按发送顺序回来"：TCP / KCP 成立，裸 UDP 会乱序与丢包。
     * 配上去不会报错地跑出一堆随机延迟 —— 那种数字比没有更坏（会被读成"UDP 抖动很大"）。
     */
    @Test
    public void inFlightWithoutReliableOrderedTransportIsRejected() {
        IllegalArgumentException failure = failureOf("--transport=udp", "--in-flight=8");

        assertTrue("失败信息必须指出只对 tcp / kcp 有意义，实际：" + failure.getMessage(),
                failure.getMessage().contains("tcp") && failure.getMessage().contains("kcp"));
    }

    /** 在途条数至少 1：0 或负数没有语义（"同时 0 条在途"不是一种负载）。 */
    @Test
    public void nonPositiveInFlightIsRejected() {
        IllegalArgumentException failure = failureOf("--transport=tcp", "--in-flight=0");

        assertTrue("失败信息必须指出 >= 1，实际：" + failure.getMessage(),
                failure.getMessage().contains(">= 1"));
    }

    /** 多端点只对 kcp 有意义：其它链路的端点结构不同，静默忽略会让"我以为在测多端点"变成假前提。 */
    @Test
    public void kcpEndpointsWithoutKcpTransportAreRejected() {
        IllegalArgumentException failure = failureOf("--transport=tcp", "--kcp-endpoints=4");

        assertTrue("失败信息必须指出只对 --transport=kcp 有意义，实际：" + failure.getMessage(),
                failure.getMessage().contains("--transport=kcp"));
    }

    /**
     * <b>多端点与丢包代理互斥</b>（2026-10-20）：代理是"一个监听端口 → 一个目标端点"，
     * 多端点需要 N 个代理与 N 套映射 —— 那样"这条数字经没经代理"就无法核对。
     * 宁可拒绝，也不给一条读不清的数字。
     */
    @Test
    public void kcpEndpointsWithLossProxyIsRejected() {
        IllegalArgumentException failure = failureOf("--transport=kcp", "--kcp-endpoints=2", "--loss=5");

        assertTrue("失败信息必须指出两者不能同时用，实际：" + failure.getMessage(),
                failure.getMessage().contains("--loss"));
    }

    /**
     * <b>每会话密钥必须与 PSK 一起用</b>（2026-10-19）。
     * <p>
     * 它是从（PSK, 登录凭证）派生的，没有 PSK 就没有派生的根。静默忽略会让"我以为在测每会话密钥"
     * 变成假前提 —— 而这条路径的吞吐与全局 PSK 完全相同，报告里看不出差别，只有留底配置能自证。
     */
    @Test
    public void perSessionKeysWithoutAeadKeyAreRejected() {
        IllegalArgumentException failure = failureOf("--transport=kcp", "--kcp-aead-per-session=true");

        assertTrue("失败信息必须点名 --kcp-aead-key，实际：" + failure.getMessage(),
                failure.getMessage().contains("--kcp-aead-key"));
    }

    /** 开关的取值只接受 true/false：写成 {@code yes} 若被当 false，这一轮就静默跑了另一种口径。 */
    @Test
    public void invalidPerSessionKeysValueIsRejected() {
        IllegalArgumentException failure = failureOf("--transport=kcp",
                "--kcp-aead-key=000102030405060708090a0b0c0d0e0f"
                        + "101112131415161718191a1b1c1d1e1f",
                "--kcp-aead-per-session=yes");

        assertTrue("失败信息必须指出只接受 true/false，实际：" + failure.getMessage(),
                failure.getMessage().contains("true/false"));
    }

    /**
     * {@code --transport-impl} 只对 {@code --engine=in-process} 有意义。
     * <p>
     * <b>为什么拒绝而不是忽略</b>：外部模式下引擎在别处跑着，它的传输实现由<b>那个 JVM</b> 决定，
     * 本工具改不了。静默接受会让「我这次是 epoll 档」变成一句假前提 —— 与 {@code --claim-port}
     * 同一条判据（2026-10-27 加）。
     */
    @Test
    public void transportImplWithExternalEngineIsRejected() {
        IllegalArgumentException failure = failureOf(
                "--engine=external", "--port=61234", "--transport-impl=nio");

        assertTrue("失败信息必须点名 --transport-impl，实际：" + failure.getMessage(),
                failure.getMessage().contains("--transport-impl"));
        assertTrue("失败信息要说明实现由被测端自己的 JVM 决定，实际：" + failure.getMessage(),
                failure.getMessage().contains("被测端"));
    }

    /** {@code --transport-impl} 给了空值必须拒绝（否则会写进一个空白系统属性）。 */
    @Test
    public void emptyTransportImplIsRejected() {
        IllegalArgumentException failure = failureOf("--transport-impl=");

        assertTrue("失败信息必须列出合法取值，实际：" + failure.getMessage(),
                failure.getMessage().contains("auto") && failure.getMessage().contains("epoll"));
    }

    /**
     * <b>广播模式下客户端压缩没有可测对象</b>（2026-12-10 加，帧压缩 T1）。
     * <p>
     * 广播模式客户端只收不发（订阅 / 补帧不是稳态流量），而服务端推帧是<b>多收件人</b>、
     * 按设计永不压缩 —— 这个参数放进去量不到任何东西，而报告里"压缩没收益"会被读成
     * "压缩没用"。必须拒绝并说清原因。
     */
    @Test
    public void clientCompressionInBroadcastModeIsRejected() {
        IllegalArgumentException failure = failureOf(
                "--mode=broadcast", "--transport=udp", "--compress-min-bytes=128");

        assertTrue("失败信息必须点名 --compress-min-bytes，实际：" + failure.getMessage(),
                failure.getMessage().contains("--compress-min-bytes"));
        assertTrue("失败信息要说明广播推帧是多收件人、按设计不压，实际：" + failure.getMessage(),
                failure.getMessage().contains("多收件人"));
    }

    /** 压缩阈值 0 才是"关闭"：负数没有语义，必须早失败而不是静默当成关闭。 */
    @Test
    public void negativeClientCompressionThresholdIsRejected() {
        IllegalArgumentException failure = failureOf("--compress-min-bytes=-1");

        assertTrue("失败信息必须指出不能为负数且 0 = 关闭，实际：" + failure.getMessage(),
                failure.getMessage().contains("不能为负数") && failure.getMessage().contains("0"));
    }

    /**
     * <b>服务端压缩的三个参数给了却没开开关</b>（2026-12-10 加，帧压缩 T1）。
     * <p>
     * 这是最典型的假前提：命令行上写着 {@code --server-compression-level=6}，读报告的人会以为
     * 这一轮压过 —— 实际一个端点都没写 {@code compression} 段。宁可拒绝，也不给一份读不清的留底。
     */
    @Test
    public void serverCompressionParametersWithoutSwitchAreRejected() {
        IllegalArgumentException failure = failureOf("--server-compression-level=6");

        assertTrue("失败信息必须点名 --server-compression=true，实际：" + failure.getMessage(),
                failure.getMessage().contains("--server-compression=true"));
    }

    /** 广播模式下服务端压缩同样没有可测对象（推帧多收件人，引擎永不压）。 */
    @Test
    public void serverCompressionInBroadcastModeIsRejected() {
        IllegalArgumentException failure = failureOf(
                "--mode=broadcast", "--transport=udp", "--server-compression=true");

        assertTrue("失败信息必须说明广播推帧是多收件人、引擎永不压，实际：" + failure.getMessage(),
                failure.getMessage().contains("多收件人"));
    }

    /**
     * 越界的压缩参数必须在<b>解析阶段</b>失败（复用引擎 {@code CompressionConfig.validate()}）。
     * <p>
     * 留到引擎启动期的现象是"引擎起不来 + 一堆 SnakeYAML 堆栈"，报错指不到是哪个键。
     */
    @Test
    public void outOfRangeServerCompressionLevelIsRejected() {
        IllegalArgumentException failure = failureOf(
                "--server-compression=true", "--server-compression-level=10");

        assertTrue("失败信息必须点名 compression.level 与合法区间，实际：" + failure.getMessage(),
                failure.getMessage().contains("compression.level")
                        && failure.getMessage().contains("0..9"));
    }

    /**
     * <b>关闭时不写 {@code compression} 段</b>（而不是写 {@code enabled: false}）。
     * <p>
     * 不写 = 端点 {@code compression} 为 {@code null} = 不压，生成的 {@code transport.yaml}
     * 与改造前逐字节一致 —— 留底目录里的新旧配置才能直接 diff，看得出"这一轮到底开没开压缩"。
     */
    @Test
    public void compressionSectionIsAbsentWhenServerCompressionIsOff() {
        setStatic("serverCompression", CompressionConfig.DISABLED);

        List<String> lines = generatedCompressionLines();
        assertTrue("关闭时必须返回空列表（写 enabled: false 会让旧配置与新配置无法直接 diff），实际："
                + lines, lines.isEmpty());
    }

    /** 打开时写的是<b>解析后的值</b>：留底目录要能自证"这一轮跑的到底是什么参数"。 */
    @Test
    public void compressionSectionUsesResolvedValuesWhenOn() {
        setStatic("serverCompression", new CompressionConfig(true, 6, 512, 65536));

        List<String> lines = generatedCompressionLines();
        String joined = String.join("\n", lines);
        assertTrue("必须写出 compression 段，实际：" + joined, joined.contains("compression:"));
        assertTrue("必须写出 enabled: true，实际：" + joined, joined.contains("enabled: true"));
        assertTrue("level 必须是解析后的值 6，实际：" + joined, joined.contains("level: 6"));
        assertTrue("minBodyBytes 必须是解析后的值 512，实际：" + joined,
                joined.contains("minBodyBytes: 512"));
        assertTrue("maxCompressBytes 必须是解析后的值 65536，实际：" + joined,
                joined.contains("maxCompressBytes: 65536"));
        assertEquals("compression 段名必须缩进 4 空格（挂在 transportEngines[] 的某项下）",
                "    compression:", lines.get(0));
        for (String line : lines) {
            if (line.trim().startsWith("#")) {
                continue;
            }
            int indent = line.indexOf(line.trim());
            assertTrue("段名缩进 4、段内键缩进 6，实际：[" + line + "]",
                    indent == 4 || indent == 6);
        }
    }

    /**
     * <b>TCP + 服务端压缩只写一个端点</b>（2026-12-10 加，帧压缩 T1 的实测踩点）。
     * <p>
     * 为了让"端点级 {@code compression}"有地方写，TCP 模式也要显式写 {@code transportEngines}。
     * 写这段的 if 分支里原来有个<b>裸 {@code else} 补 UDP 端点</b>（那是 UDP 模式的第二个端点），
     * 于是 TCP + 压缩会多出一个<b>同端口的 UDP 端点</b> —— 引擎启动期直接报
     * "transportEngines[1] 与 [0] 配了同一个端口"，压测根本没开始。
     * 判据取的是"端点条数"而不是"有没有报错"，因为报错发生在 main 深处。
     */
    @Test
    public void tcpServerCompressionConfigHasExactlyOneEndpoint() throws IOException {
        setStatic("serverCompression", new CompressionConfig(true, 1, 512, 65536));
        try {
            Path dir = tmp.newFolder().toPath();
            writeEngineConfig(dir, 12345, "TCP");

            String yaml = Files.readString(dir.resolve("transport.yaml"), StandardCharsets.UTF_8);
            assertEquals("TCP + 服务端压缩只能有一个端点（多写一个同端口端点 = 引擎启动期失败），实际：\n" + yaml,
                    1, countOccurrences(yaml, "- className:"));
            assertFalse("TCP 模式不该出现 UDP 引擎，实际：\n" + yaml, yaml.contains("UdpNettyEngine"));
            assertTrue("端点下必须写出 compression 段，实际：\n" + yaml, yaml.contains("    compression:"));
            assertTrue("compression 段里 enabled 必须是 true，实际：\n" + yaml, yaml.contains("enabled: true"));
        } finally {
            setStatic("serverCompression", CompressionConfig.DISABLED);
        }
    }

    /**
     * <b>UDP + 服务端压缩：两个端点，压缩块只挂在被测端点上</b>（2026-12-10 加）。
     * <p>
     * 与上一条成对：把"裸 else"改成"else if (UDP)"时最容易顺手改坏的就是 UDP 这条原路径。
     * 两个端点都得在（可靠通道 + 被测链路），但 {@code compression} 只挂在<b>被测</b>端点上：
     * 可靠通道只跑一次测试登录、不是压测对象，给它开压缩只会把"这一轮的收益"算进一条
     * 与吞吐无关的连接里（读报告时也就分不清收益来自哪条链路）。
     */
    @Test
    public void udpServerCompressionConfigKeepsBothEndpointsButCompressesOnlyTheMeasuredOne() throws IOException {
        setStatic("serverCompression", new CompressionConfig(true, 1, 512, 65536));
        try {
            Path dir = tmp.newFolder().toPath();
            writeEngineConfig(dir, 12346, "UDP");

            String yaml = Files.readString(dir.resolve("transport.yaml"), StandardCharsets.UTF_8);
            assertEquals("UDP 模式必须是两个端点（可靠通道 + 被测链路），实际：\n" + yaml,
                    2, countOccurrences(yaml, "- className:"));
            assertTrue("可靠通道端点必须在，实际：\n" + yaml, yaml.contains("TCPNettyEngine"));
            assertTrue("被测端点必须在，实际：\n" + yaml, yaml.contains("UdpNettyEngine"));
            assertEquals("compression 段只挂被测端点一个（可靠通道不是压测对象），实际：\n" + yaml,
                    1, countOccurrences(yaml, "compression:"));
            assertTrue("被测端点下必须写出 compression 段，实际：\n" + yaml,
                    yaml.contains("    compression:\n      # 出站压缩"));
        } finally {
            setStatic("serverCompression", CompressionConfig.DISABLED);
        }
    }

    /**
     * <b>TCP 不开服务端压缩时不写 {@code transport.yaml}</b>（2026-12-10 加）。
     * <p>
     * TCP 一直走"不配 transportEngines → 单个 TCP 引擎用 tcpServerPort"这条历史路径；
     * 留底配置与旧运行逐字节一致，新旧结果目录才能直接 diff。
     */
    @Test
    public void tcpWithoutServerCompressionWritesNoTransportYaml() throws IOException {
        setStatic("serverCompression", CompressionConfig.DISABLED);
        Path dir = tmp.newFolder().toPath();
        writeEngineConfig(dir, 12347, "TCP");

        assertFalse("TCP 且压缩关闭时不该出现 transport.yaml（那会让旧配置与新配置无法直接 diff）",
                Files.exists(dir.resolve("transport.yaml")));
    }

    /**
     * <b>认领帧永不压缩</b>（2026-12-10 加，帧压缩 T1）。
     * <p>
     * 引擎在"拆帧之前"就按数据报的原始形状校验认领帧（{@code UdpClaimProtocol.isClaimFrame}：
     * 必须 22 字节、类型字节在固定位置）。压成 103 后形状变了 → 整包被当非法数据报丢弃，
     * 现象是"认领永远超时"，而两边都不报错 —— 所以即使压缩开关打开，认领帧也必须原样发出。
     */
    @Test
    public void claimFrameIsNeverCompressedEvenWhenCompressionIsOn() {
        byte[] claim = claimFrame(new byte[OwnEngineClaimProtocol.TOKEN_BYTES]);
        setStatic("compressMinBodyBytes", 1);
        try {
            byte[] sent = compressIfEnabled(claim);
            assertArrayEquals("认领帧必须原样发出（形状被拆帧前的校验依赖），实际 type="
                    + sent[4], claim, sent);

            // 对照：同样开关下普通业务帧必须被压成 103 —— 否则上面的断言可能只是"压缩根本没开"
            byte[] payload = new byte[4096];
            java.util.Arrays.fill(payload, (byte) 'a');
            byte[] normal = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "0_1", payload);
            byte[] compressed = compressIfEnabled(normal);
            assertEquals("普通帧在同样开关下必须被压成 103（证明开关真的生效）",
                    MessageCodec.TYPE_COMPRESSED_ENVELOPE, compressed[4]);
        } finally {
            setStatic("compressMinBodyBytes", 0);
        }
    }

    /**
     * {@code parseBody} 必须<b>先解包再校验类型</b>：服务端开压缩时响应是 103，
     * 拿 103 与期望类型比会把"一切正常"判成"意外的响应帧"。
     */
    @Test
    public void parseBodyUnwrapsCompressedResponseBeforeTypeCheck() throws IOException {
        byte[] payload = new byte[4096];
        java.util.Arrays.fill(payload, (byte) 'a');
        byte[] plain = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "0_1", payload);
        byte[] compressed = MessageCodec.maybeCompress(plain, 128);
        assertEquals("这条用例要求真的被压了（否则测不到解包路径）",
                MessageCodec.TYPE_COMPRESSED_ENVELOPE, compressed[4]);

        byte[] body = parseBody(compressed, compressed.length, MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ);
        assertArrayEquals("解出的 body 必须是原帧类型字节之后的部分",
                java.util.Arrays.copyOfRange(plain, 5, plain.length), body);
    }

    /** 解包之后类型校验仍然生效：内层类型不对必须报错（否则"响应串了"会被静默吃掉）。 */
    @Test
    public void parseBodyStillRejectsAMismatchedInnerType() throws IOException {
        byte[] plain = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, "0_1", new byte[4096]);
        byte[] compressed = MessageCodec.maybeCompress(plain, 128);
        try {
            parseBody(compressed, compressed.length, MessageCodec.TYPE_PING_PONG);
            fail("内层类型与期望不符时必须报错");
        } catch (IOException expected) {
            assertTrue("失败信息要带上实际/期望类型，实际：" + expected.getMessage(),
                    expected.getMessage().contains("意外的响应帧")
                            && expected.getMessage().contains("type=2"));
        }
    }

    /** 反射调 {@code main}，返回它抛出的 {@link IllegalArgumentException}。 */
    private static IllegalArgumentException failureOf(String... args) {
        try {
            Method main = RunOwnEngineBaseline.class.getMethod("main", String[].class);
            main.invoke(null, (Object) args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IllegalArgumentException) {
                return (IllegalArgumentException) cause;
            }
            throw new AssertionError("期望 IllegalArgumentException，实际：" + cause, cause);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("调用 main 失败：" + e, e);
        }
        fail("参数 " + String.join(" ", args) + " 应当被拒绝，但 main 正常返回了");
        throw new AssertionError("unreachable");
    }

    // ---- 帧压缩（2026-12-10，T1）用到的反射辅助 ----
    // 这些是 RunOwnEngineBaseline 的私有静态实现（压缩判据 / YAML 生成 / 解包），
    // 直接调 main 无法只验其中一段（main 会起引擎、写结果目录），所以用反射调它们。

    /** 设置 {@code RunOwnEngineBaseline} 的私有静态字段（压缩开关存在静态字段里）。 */
    private static void setStatic(String name, Object value) {
        try {
            Field field = RunOwnEngineBaseline.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(null, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("设置静态字段 " + name + " 失败：" + e, e);
        }
    }

    /** {@code RunOwnEngineBaseline.compressionYamlLines()}：端点级 {@code compression} 段的 YAML 行。 */
    @SuppressWarnings("unchecked")
    private static List<String> generatedCompressionLines() {
        try {
            Method method = RunOwnEngineBaseline.class.getDeclaredMethod("compressionYamlLines");
            method.setAccessible(true);
            return (List<String>) method.invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("调用 compressionYamlLines 失败：" + e, e);
        }
    }

    /** {@code RunOwnEngineBaseline.compressIfEnabled(byte[])}：三条链路共用的上行压缩入口。 */
    private static byte[] compressIfEnabled(byte[] frame) {
        try {
            Method method = RunOwnEngineBaseline.class.getDeclaredMethod("compressIfEnabled", byte[].class);
            method.setAccessible(true);
            return (byte[]) method.invoke(null, frame);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("调用 compressIfEnabled 失败：" + e, e);
        }
    }

    /** {@code RunOwnEngineBaseline.claimFrame(byte[])}：22 字节的 UDP/KCP 认领帧。 */
    private static byte[] claimFrame(byte[] token) {
        try {
            Method method = RunOwnEngineBaseline.class.getDeclaredMethod("claimFrame", byte[].class);
            method.setAccessible(true);
            return (byte[]) method.invoke(null, (Object) token);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("调用 claimFrame 失败：" + e, e);
        }
    }

    /**
     * {@code RunOwnEngineBaseline.writeEngineConfig(...)}：只跑"配置生成"这一段，不起引擎。
     * <p>
     * 它的两个枚举参数（{@code LoadMode} / {@code TransportKind}）都是私有嵌套类型，
     * 测试类<b>无法直接引用</b>，所以按方法签名取参数类型、再按名字取枚举常量。
     * 模式固定 {@code PINGPONG}：只验 {@code transport.yaml} 的端点形状，不需要泳道夹具。
     * {@code inByteNumLimit} / {@code claimTimeoutMs} 取 main 的默认值（65536 / 0）。
     */
    private static void writeEngineConfig(Path configDir, int port, String transportName) throws IOException {
        try {
            Method method = null;
            for (Method candidate : RunOwnEngineBaseline.class.getDeclaredMethods()) {
                if (candidate.getName().equals("writeEngineConfig")) {
                    method = candidate;
                }
            }
            if (method == null) {
                throw new AssertionError("找不到 writeEngineConfig（方法被改名了？）");
            }
            method.setAccessible(true);
            Class<?>[] params = method.getParameterTypes();
            Object mode = enumConstant(params[3], "PINGPONG");
            Object transport = enumConstant(params[4], transportName);
            // 认领模式（UDP / KCP）的可靠通道端口必须与被测端口不同：同端口时引擎启动期直接报
            // "transportEngines[1] 与 [0] 配了同一个端口"，本用例就验不到端点形状了。
            int claimTcpPort = (transportName.equals("UDP") || transportName.equals("KCP")) ? port + 1 : -1;
            method.invoke(null, configDir, port, claimTcpPort, mode, transport, 65536, 0);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new AssertionError("writeEngineConfig 抛出了非 IOException：" + cause, cause);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("调用 writeEngineConfig 失败：" + e, e);
        }
    }

    /** 按名字取私有枚举的常量（枚举类型本身在测试类里不可见）。 */
    private static Object enumConstant(Class<?> enumType, String name) {
        for (Object constant : enumType.getEnumConstants()) {
            if (((Enum<?>) constant).name().equals(name)) {
                return constant;
            }
        }
        throw new AssertionError("枚举 " + enumType.getName() + " 里没有常量 " + name);
    }

    /** 子串出现次数：用来数"端点条数"与"compression 段条数"，比断言字符串更好读。 */
    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while ((from = text.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }

    /** {@code RunOwnEngineBaseline.parseBody(byte[], int, byte)}：反射包装，{@link IOException} 原样抛出。 */
    private static byte[] parseBody(byte[] bytes, int length, byte expectedType) throws IOException {
        try {
            Method method = RunOwnEngineBaseline.class.getDeclaredMethod(
                    "parseBody", byte[].class, int.class, byte.class);
            method.setAccessible(true);
            return (byte[]) method.invoke(null, bytes, length, expectedType);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new AssertionError("parseBody 抛出了非 IOException：" + cause, cause);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("调用 parseBody 失败：" + e, e);
        }
    }
}