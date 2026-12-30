package com.zyd.game.windowbench.client;

import com.zyd.game.windowbench.DistributionLayout;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 定位压测端需要的 proto 产物（描述符集合、cmd 映射）。
 * <p>
 * <b>唯一权威来源：当前仓库的 {@code proto/}</b>（见 {@code game-platform/proto/README.md}）。
 * 不再搜索外部工程目录（例如 {@code ../../server/pjc5-mainserver/target/generated-sources}）——
 * 那些产物不属于本仓库，也不受本仓库的 {@code tools/proto-gen --check} 守护，
 * 一旦命中会让压测对着另一份协议跑而毫无察觉。
 * <p>
 * 定位顺序：
 * <ol>
 *   <li>系统属性 {@code windowbench.proto.descSet} / {@code windowbench.proto.mapping}
 *       （显式覆盖，用于把协议产物换到另一处检出或发行包）；</li>
 *   <li><b>发行包布局</b>：{@code <发行根>/proto}（见 {@link DistributionLayout}）——
 *       拷到没有仓库的机器上时用这条；</li>
 *   <li><b>当前仓库根</b>：{@code <仓库根>/proto}（含各协议面的 {@code ds/*.ds} 与
 *       {@code mapping/*.xml}）。两个池都递归扫描，所以两个键指向同一个目录即可读到全部协议面。</li>
 * </ol>
 * 找不到就<b>明确报错</b>，而不是让后面每个 cmd 都查不到类名。
 */
public final class ProtoAssets {

    public static final String PROP_DESC_SET = "windowbench.proto.descSet";
    public static final String PROP_MAPPING = "windowbench.proto.mapping";

    /** 仓库根下唯一的协议目录。 */
    public static final String REPO_PROTO_DIR = "proto";

    private ProtoAssets() {
    }

    /**
     * 描述符集合目录（含 {@code .ds} 文件）；找不到时抛异常。
     */
    public static Path descriptorSetDir() {
        Path found = findDescriptorSetDir();
        if (found == null) {
            throw new IllegalStateException("找不到 proto 描述符集合；只认当前仓库的 " + REPO_PROTO_DIR
                    + "（发行包里为 " + DistributionLayout.PROTO + "，发行根="
                    + DistributionLayout.root() + "），当前工作目录=" + Paths.get("").toAbsolutePath()
                    + "。可用 -D" + PROP_DESC_SET + "=<目录> 显式指定");
        }
        return found;
    }

    /**
     * 协议产物是否可用（<b>不抛异常</b>）。供需要先探测再决定行为的调用方使用。
     */
    public static boolean isDescriptorSetAvailable() {
        Path descSet = findDescriptorSetDir();
        return descSet != null && Files.isDirectory(descSet) && Files.exists(mappingXml());
    }

    private static Path findDescriptorSetDir() {
        String override = System.getProperty(PROP_DESC_SET);
        if (override != null && !override.isEmpty()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        Path fromDistribution = DistributionLayout.find(DistributionLayout.PROTO);
        if (fromDistribution != null && hasDescriptorSets(fromDistribution)) {
            return fromDistribution;
        }
        Path repoProto = findRepoProto();
        return repoProto != null && hasDescriptorSets(repoProto) ? repoProto : null;
    }

    /**
     * cmd 映射路径（发行包与仓库下都是含 {@code mapping/*.xml} 的 {@code proto/} 目录，两个池都会递归扫描）。
     */
    public static Path mappingXml() {
        String override = System.getProperty(PROP_MAPPING);
        if (override != null && !override.isEmpty()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        Path fromDistribution = DistributionLayout.find(DistributionLayout.PROTO);
        if (fromDistribution != null && hasMappingXml(fromDistribution)) {
            return fromDistribution;
        }
        Path repoProto = findRepoProto();
        if (repoProto != null) {
            return repoProto;
        }
        throw new IllegalStateException("找不到 proto 映射；只认当前仓库的 " + REPO_PROTO_DIR
                + "（发行包里为 " + DistributionLayout.PROTO + "，发行根="
                + DistributionLayout.root() + "），当前工作目录=" + Paths.get("").toAbsolutePath()
                + "。可用 -D" + PROP_MAPPING + "=<路径> 显式指定");
    }

    /** 从当前工作目录向上找本仓库的 {@code proto/}（不向下钻其它工程）。 */
    static Path findRepoProto() {
        Path cursor = Paths.get("").toAbsolutePath().normalize();
        while (cursor != null) {
            Path candidate = cursor.resolve(REPO_PROTO_DIR).normalize();
            if (Files.isDirectory(candidate) && hasDescriptorSets(candidate) && hasMappingXml(candidate)) {
                return candidate;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    private static boolean hasDescriptorSets(Path root) {
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            return walk.anyMatch(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".ds"));
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static boolean hasMappingXml(Path root) {
        if (Files.isRegularFile(root) && root.getFileName().toString().endsWith(".xml")) {
            return true;
        }
        if (!Files.isDirectory(root)) {
            return false;
        }
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            return walk.anyMatch(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".xml"));
        } catch (java.io.IOException e) {
            return false;
        }
    }
}
