package com.zyd.game.windowbench.client;

import com.zyd.game.windowbench.ArtifactLocator;
import com.zyd.game.windowbench.DistributionLayout;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 定位 proto 产物（描述符集合、cmd 映射）的约定。
 * <p>
 * 协议定义与产物已归本工程所有：仓库根的 {@code proto/} 下放 {@code .proto}、{@code .ds} 与
 * {@code mapping/*.xml}，描述符池与映射池都支持递归扫描目录，因此 {@code proto/} 根可同时作为
 * 描述符目录与映射根。老的外部业务服工程 {@code target/generated-sources/proto_*} 仅作为兼容回退。
 *
 * <h2>定位顺序</h2>
 * <ol>
 *   <li>系统属性 {@code windowbench.proto.descSet} / {@code windowbench.proto.mapping}（最高优先级）；</li>
 *   <li><b>仓库自有 proto</b>：从当前工作目录向上找到含
 *       {@code com/zyd/game/gameserver/user/ds/user_messages.ds} 与对应 {@code mapping/user.xml}
 *       的 {@code proto/} 目录（见 {@link ArtifactLocator}）；</li>
 *   <li><b>发行包布局</b>：{@code <发行根>/proto/proto_desc_set}（见 {@link DistributionLayout}）——
 *       打成发行包拷到别的机器（通常是 Linux）时用这条，那里没有仓库；</li>
 *   <li>兼容回退：从当前工作目录逐级向上找任一模块下的
 *       {@code target/generated-sources/proto_desc_set}。</li>
 * </ol>
 * 找不到就<b>明确报错</b>，而不是让后面每个 cmd 都查不到类名。
 */
public final class ProtoAssets {

    public static final String PROP_DESC_SET = "windowbench.proto.descSet";
    public static final String PROP_MAPPING = "windowbench.proto.mapping";

    /** 仓库自有 proto 根的识别文件（相对 {@code proto/}）。 */
    private static final String REPO_PROTO_DESC_MARKER = "com/zyd/game/gameserver/user/ds/user_messages.ds";
    private static final String REPO_PROTO_MAPPING_MARKER = "com/zyd/game/gameserver/user/mapping/user.xml";

    /** 相对「某个模块根」的兼容回退路径（模块根由 {@link ArtifactLocator} 在向上查找时确定）。 */
    private static final String DESC_SET_RELATIVE = "target/generated-sources/proto_desc_set";
    private static final String MAPPING_RELATIVE = "target/generated-sources/proto_mapping/proto_mapping.xml";

    private ProtoAssets() {
    }

    /**
     * 描述符集合目录（含 {@code .ds} 文件；默认是仓库自有 {@code proto/} 根）。
     */
    public static Path descriptorSetDir() {
        Path found = findDescriptorSetDir();
        if (found == null) {
            throw new IllegalStateException("找不到 proto 描述符集合；从 " + Paths.get("").toAbsolutePath()
                    + " 向上没有找到仓库自有 proto/（应含 " + REPO_PROTO_DESC_MARKER + "），"
                    + "也没有 " + DESC_SET_RELATIVE
                    + "，发行包里也没有 " + DistributionLayout.PROTO_DESC_SET
                    + "（发行根=" + DistributionLayout.root() + "）"
                    + "。请确认 game-platform/proto 完整，或用 -D" + PROP_DESC_SET + "=<目录> 指定");
        }
        return found;
    }

    /**
     * 描述符集合是否可用（<b>不抛异常</b>）。供诊断与兼容调用方使用。
     */
    public static boolean isDescriptorSetAvailable() {
        return findDescriptorSetDir() != null;
    }

    private static Path findDescriptorSetDir() {
        String override = System.getProperty(PROP_DESC_SET);
        if (override != null && !override.isEmpty()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        Path repoProto = findRepoProtoRoot();
        if (repoProto != null) {
            return repoProto;
        }
        Path fromDistribution = DistributionLayout.find(DistributionLayout.PROTO_DESC_SET);
        if (fromDistribution != null) {
            return fromDistribution;
        }
        return ArtifactLocator.searchUpwards(DESC_SET_RELATIVE);
    }

    /**
     * cmd 映射路径（仓库自有签出下是 {@code proto/} 目录，递归读取其中的 {@code mapping/*.xml}；
     * 发行包/兼容回退下是单个 {@code proto_mapping.xml}）。
     */
    public static Path mappingXml() {
        String override = System.getProperty(PROP_MAPPING);
        if (override != null && !override.isEmpty()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        Path repoProto = findRepoProtoRoot();
        if (repoProto != null) {
            return repoProto;
        }
        Path fromDistribution = DistributionLayout.find(DistributionLayout.PROTO_MAPPING);
        if (fromDistribution != null) {
            return fromDistribution;
        }
        Path found = ArtifactLocator.searchUpwards(MAPPING_RELATIVE);
        if (found == null) {
            throw new IllegalStateException("找不到 proto 映射；从 " + Paths.get("").toAbsolutePath()
                    + " 向上没有找到仓库自有 proto/（应含 " + REPO_PROTO_MAPPING_MARKER + "），"
                    + "也没有 " + MAPPING_RELATIVE
                    + "，发行包里也没有 " + DistributionLayout.PROTO_MAPPING
                    + "（发行根=" + DistributionLayout.root() + "）"
                    + "。请确认 game-platform/proto 完整，或用 -D" + PROP_MAPPING + "=<路径> 指定");
        }
        return found;
    }

    private static Path findRepoProtoRoot() {
        Path marker = ArtifactLocator.searchUpwards("proto/" + REPO_PROTO_DESC_MARKER);
        if (marker == null) {
            return null;
        }
        for (Path cursor = marker.getParent(); cursor != null; cursor = cursor.getParent()) {
            if (Files.isRegularFile(cursor.resolve(REPO_PROTO_DESC_MARKER))
                    && Files.isRegularFile(cursor.resolve(REPO_PROTO_MAPPING_MARKER))) {
                return cursor;
            }
        }
        return null;
    }
}
