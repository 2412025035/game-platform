package com.zyd.game.windowbench.client;

import com.zyd.game.windowbench.ArtifactLocator;
import com.zyd.game.windowbench.DistributionLayout;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 定位 proto 产物（描述符集合、cmd 映射）的约定。
 * <p>
 * 这两份产物由<b>业务服工程</b>的 {@code generate-sources} 生成，<b>不在任何 jar 里</b>，
 * 也不在 classpath 上，只能按路径找。为了"在 IDE 里点运行就能跑"，这里按约定自动定位，
 * 同时保留覆盖入口用于把压测端指向另一份协议。
 *
 * <h2>定位顺序</h2>
 * <ol>
 *   <li>系统属性 {@code windowbench.proto.descSet} / {@code windowbench.proto.mapping}（最高优先级）；</li>
 *   <li><b>发行包布局</b>：{@code <发行根>/proto/proto_desc_set}（见 {@link DistributionLayout}）——
 *       打成发行包拷到别的机器（通常是 Linux）时用这条，那里没有仓库；</li>
 *   <li>从当前工作目录逐级向上找任一模块下的 {@code target/generated-sources/proto_desc_set}
 *       （见 {@link ArtifactLocator}；不写死模块名，因为产出它的模块可能改名或搬家）。</li>
 * </ol>
 * 找不到就<b>明确报错</b>，而不是让后面每个 cmd 都查不到类名。
 */
public final class ProtoAssets {

    public static final String PROP_DESC_SET = "windowbench.proto.descSet";
    public static final String PROP_MAPPING = "windowbench.proto.mapping";

    /** 相对「某个模块根」的产物路径（模块根由 {@link ArtifactLocator} 在向上查找时确定）。 */
    private static final String DESC_SET_RELATIVE = "target/generated-sources/proto_desc_set";
    private static final String MAPPING_RELATIVE = "target/generated-sources/proto_mapping/proto_mapping.xml";

    private ProtoAssets() {
    }

    /**
     * 描述符集合目录（含 {@code .ds} 文件）。
     */
    public static Path descriptorSetDir() {
        Path found = findDescriptorSetDir();
        if (found == null) {
            throw new IllegalStateException("找不到 proto 描述符集合；从 " + Paths.get("").toAbsolutePath()
                    + " 向上没有找到任一模块下的 " + DESC_SET_RELATIVE
                    + "，发行包里也没有 " + DistributionLayout.PROTO_DESC_SET
                    + "（发行根=" + DistributionLayout.root() + "）"
                    + "。请先构建产出 proto 的工程，或用 -D" + PROP_DESC_SET + "=<目录> 指定");
        }
        return found;
    }

    /**
     * 描述符集合是否可用（<b>不抛异常</b>）。
     *
     * <p><b>为什么需要它</b>：这份产物由<b>外部业务服工程</b>生成，不在任何 jar 里 ——
     * 纯 {@code game-platform/} 检出（没有那个工程的 {@code target/}）时它不存在。
     * 依赖它的用例应当<b>显式跳过</b>（{@code Assume}），而不是让整个构建红在一片
     * 「找不到 proto 描述符集合」上：那会把「缺外部产物」与「代码坏了」混成同一件事。
     *
     * <p>生产路径（压测端）仍走 {@link #descriptorSetDir()} 的<b>硬失败</b> ——
     * 压测端找不到协议就没法工作，静默跳过只会让人以为「压测跑通了」。
     */
    public static boolean isDescriptorSetAvailable() {
        return findDescriptorSetDir() != null;
    }

    private static Path findDescriptorSetDir() {
        String override = System.getProperty(PROP_DESC_SET);
        if (override != null && !override.isEmpty()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        Path fromDistribution = DistributionLayout.find(DistributionLayout.PROTO_DESC_SET);
        if (fromDistribution != null) {
            return fromDistribution;
        }
        return ArtifactLocator.searchUpwards(DESC_SET_RELATIVE);
    }

    /**
     * cmd 映射 XML。
     */
    public static Path mappingXml() {
        String override = System.getProperty(PROP_MAPPING);
        if (override != null && !override.isEmpty()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        Path fromDistribution = DistributionLayout.find(DistributionLayout.PROTO_MAPPING);
        if (fromDistribution != null) {
            return fromDistribution;
        }
        Path found = ArtifactLocator.searchUpwards(MAPPING_RELATIVE);
        if (found == null) {
            throw new IllegalStateException("找不到 proto_mapping.xml；从 " + Paths.get("").toAbsolutePath()
                    + " 向上没有找到任一模块下的 " + MAPPING_RELATIVE
                    + "，发行包里也没有 " + DistributionLayout.PROTO_MAPPING
                    + "（发行根=" + DistributionLayout.root() + "）"
                    + "。请先构建产出 proto 的工程，或用 -D" + PROP_MAPPING + "=<文件> 指定");
        }
        return found;
    }
}
