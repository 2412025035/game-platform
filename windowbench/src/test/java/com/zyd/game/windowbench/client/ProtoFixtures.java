package com.zyd.game.windowbench.client;

/**
 * 用例前置：<b>当前仓库 {@code proto/}</b> 下的协议产物必须可用，否则显式跳过。
 *
 * <p><b>两类用例的分工</b>：
 * <ul>
 *   <li><b>机制用例</b>（{@link PbCodecMechanicsTest}）用自有代码生成夹具
 *       （{@link CodecMechanicsProtocol}），永远执行，覆盖编码/解码/缓冲复用/失败快速；</li>
 *   <li><b>契约用例</b>（{@link PbCodecTest}、{@link EngineWireCompatibilityTest}、
 *       {@link EngineWebSocketRoundTripTest}、{@link WebSocketTransportTest} 等）
 *       对着当前仓库 {@code proto/} 的真实产物跑，缺产物时用本类显式跳过。</li>
 * </ul>
 *
 * <p><b>为什么契约用例不能改用夹具</b>：那一层的唯一价值是「字节与线上一致」。
 * 用夹具只能证明代码能跑通，证明不了协议对得上 —— 那会让压测在协议漂移时「看起来正常」。
 *
 * <p><b>不是静默通过</b>：JUnit 的 {@code Assume} 会让用例记为 <b>skipped</b>，报告里看得见；
 * 当前仓库的 {@code proto/} 已入库，正常检出下这些用例都会执行。
 *
 * <p><b>生产路径不跳过</b>：压测端（{@code ProtoAssets.descriptorSetDir()}）找不到协议仍然硬失败 ——
 * 压测端缺协议就没法工作，静默跳过只会让人以为「压测跑通了」。
 */
public final class ProtoFixtures {

    private ProtoFixtures() {
    }

    /** 协议产物不可用时把当前用例（或整个类，若在 {@code @BeforeClass} 里调用）标记为 skipped。 */
    public static void assumeProtoAssetsAvailable() {
        org.junit.Assume.assumeTrue("当前仓库 " + ProtoAssets.REPO_PROTO_DIR
                        + " 下找不到 proto 产物（.ds 与 mapping/*.xml）；"
                        + "契约用例需用 -D" + ProtoAssets.PROP_DESC_SET + "=<目录> / -D"
                        + ProtoAssets.PROP_MAPPING + "=<路径> 指向协议根",
                ProtoAssets.isDescriptorSetAvailable());
    }
}
