package com.zyd.game.windowbench.tools;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import org.junit.Test;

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
 */
public class RunOwnEngineBaselineOptionsTest {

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
}
