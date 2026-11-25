package com.zyd.game.windowbench.client;

import org.junit.Assume;

/**
 * 用例前置：<b>需要外部工程生成的 proto 产物</b>时显式跳过，而不是让构建红在「找不到描述符集合」上。
 *
 * <p><b>为什么需要这一层</b>：`proto_desc_set` / `proto_mapping.xml` 由外部业务服工程
 * （`server/pjc5-mainserver` 的 {@code generate-sources}）产出，<b>不在任何 jar 里</b>。
 * 纯 `platform/` 检出（没有那份 {@code target/}）时，所有依赖它的用例都会抛
 * `IllegalStateException: 找不到 proto 描述符集合` —— 那会把「缺外部产物」与「代码坏了」
 * 混成同一件事，而 T07 的判据是「无 server 源码/产物时可构建」。
 *
 * <p><b>不是静默通过</b>：JUnit 的 {@code Assume} 会让用例记为 <b>skipped</b>，
 * 报告里看得见；而在有外部产物的开发环境里它们照常执行。
 *
 * <p><b>生产路径不跳过</b>：压测端（{@code ProtoAssets.descriptorSetDir()}）找不到协议仍然硬失败 ——
 * 压测端缺协议就没法工作，静默跳过只会让人以为「压测跑通了」。
 */
public final class ProtoFixtures {

    private ProtoFixtures() {
    }

    /** 描述符集合不可用时把当前用例（或整个类，若在 {@code @BeforeClass} 里调用）标记为 skipped。 */
    public static void assumeProtoAssetsAvailable() {
        Assume.assumeTrue("需要外部工程生成的 proto 产物（target/generated-sources/proto_desc_set，"
                        + "通常来自 server/pjc5-mainserver 的构建）；纯 platform 检出时本用例跳过，"
                        + "要用 -D" + ProtoAssets.PROP_DESC_SET + "=<目录> 指定",
                ProtoAssets.isDescriptorSetAvailable());
    }
}
