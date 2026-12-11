package com.zyd.game.windowbench.client;

import org.junit.Assume;

/**
 * 用例前置：<b>需要外部工程生成的 proto 产物</b>时显式跳过，而不是让构建红在「找不到描述符集合」上。
 *
 * <p><b>两类用例的分工（2026-11-30 明确）</b>：
 * <ul>
 *   <li><b>机制用例</b>（{@link PbCodecMechanicsTest}）用自有的代码生成夹具
 *       （{@link CodecMechanicsProtocol}），<b>永远执行</b>，覆盖编码/解码/缓冲复用/失败快速；</li>
 *   <li><b>契约用例</b>（{@link PbCodecTest}、{@link EngineWireCompatibilityTest}、
 *       {@link EngineWebSocketRoundTripTest}、{@link WebSocketTransportTest} 等）
 *       必须对着真实协议产物跑，缺产物时用本类显式跳过。</li>
 * </ul>
 *
 * <p><b>为什么契约用例不能改用夹具</b>：那一层的唯一价值是「字节与线上一致」。
 * 用夹具只能证明代码能跑通，证明不了协议对得上 —— 那会让压测在协议漂移时「看起来正常」。
 *
 * <p><b>不是静默通过</b>：JUnit 的 {@code Assume} 会让用例记为 <b>skipped</b>，
 * 报告里看得见；而在有真实产物的开发环境里它们照常执行。
 *
 * <p><b>生产路径不跳过</b>：压测端（{@code ProtoAssets.descriptorSetDir()}）找不到协议仍然硬失败 ——
 * 压测端缺协议就没法工作，静默跳过只会让人以为「压测跑通了」。
 */
public final class ProtoFixtures {

    private ProtoFixtures() {
    }

    /** 描述符集合不可用时把当前用例（或整个类，若在 {@code @BeforeClass} 里调用）标记为 skipped。 */
    public static void assumeProtoAssetsAvailable() {
        Assume.assumeTrue("需要外部业务服工程生成的 proto 产物（target/generated-sources/proto_desc_set）；"
                        + "纯 game-platform 检出时本用例跳过（机制覆盖见 PbCodecMechanicsTest），"
                        + "要用 -D" + ProtoAssets.PROP_DESC_SET + "=<目录> 指定",
                ProtoAssets.isDescriptorSetAvailable());
    }
}
