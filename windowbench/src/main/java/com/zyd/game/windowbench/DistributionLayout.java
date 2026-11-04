package com.zyd.game.windowbench;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 发行包（assembly 产出的目录/zip）里的路径约定。
 * <p>
 * 存在的理由：这个工具<b>不只在 IDE 里跑</b> —— 打成发行包之后会被拷到别的机器（通常是 Linux）上，
 * 那里没有仓库、没有 {@code 上游业务服工程/target/generated-sources}，
 * 所以"从当前工作目录逐级向上找仓库"那条定位方式必然失效。
 * <p>
 * 发行包布局（与 {@code 旧版压测工程} 一致，照抄现成约定而不是另发明一套）：
 * <pre>{@code
 * windowbench/
 *   bin/                        本模块自己的 class（assembly 的 fileSet）
 *   lib/                        所有依赖 jar
 *   proto/proto_desc_set/       protobuf 描述符集合（.ds）
 *   proto/proto_mapping/        cmd 映射 XML
 *   config/                     放你自己的 msWorkspaceConfig.xml（可选，见下）
 *   scenarios/  targets/        编排与清单 XML
 *   windowbench.sh / .bat       启动脚本
 * }</pre>
 * <p>
 * <b>为什么 {@code config/} 里默认没有东西</b>：{@code msWorkspaceConfig.xml} 里有数据库连接
 * （含密码，虽然加密了）。把带凭据的文件打进发行包等于把凭据随包传播 ——
 * 需要 {@code --zone=auto} 的人自己把它拷进 {@code config/}（或用 {@code -Dwindowbench.workspace.config=}）。
 * 这一步是<b>有意的</b>，不是漏了。
 *
 * <h2>怎么推出发行根</h2>
 * 用本类所在的位置（{@code CodeSource}）反推，而不是用当前工作目录：
 * 使用者可能在任意目录执行 {@code /opt/windowbench/windowbench.sh}，
 * 用工作目录推会找错地方。规则：
 * <ul>
 *   <li>本类是目录且名字是 {@code bin}（发行包布局）或 {@code classes}（IDE/Maven 布局）
 *       → 它的父目录就是根；</li>
 *   <li>本类在 jar 里（{@code lib/xxx.jar}）→ jar 所在 {@code lib} 的父目录才是根；</li>
 *   <li>其它情况 → 视作"不在发行包里"，返回 null，由调用方回退到别的定位方式。</li>
 * </ul>
 * <p>
 * 三种情况其实都归结为"包含它的那个约定目录（{@code bin} / {@code lib} / {@code classes}）
 * 的父目录"，但<b>必须显式列出这三个名字</b>：放宽成"任意目录的父目录"会在错误的位置找
 * {@code proto/}，那种失败比直接返回 null 难查得多。
 * <p>
 * 这条规则有 {@code DistributionLayoutTest} 用合成的目录树钉住（不依赖真实发行包）。
 */
public final class DistributionLayout {

    /** 发行包内 proto 描述符集合的相对路径。 */
    public static final String PROTO_DESC_SET = "proto/proto_desc_set";

    /** 发行包内 cmd 映射 XML 的相对路径。 */
    public static final String PROTO_MAPPING = "proto/proto_mapping/proto_mapping.xml";

    /** 发行包内放置使用者自备配置的目录。 */
    public static final String CONFIG_DIR = "config";

    private DistributionLayout() {
    }

    /**
     * 发行包根目录；不在发行包里时返回 {@code null}。
     */
    public static Path root() {
        return rootOf(codeSourceLocation());
    }

    /**
     * 发行包内的相对路径；不在发行包里或该路径不存在时返回 {@code null}。
     */
    public static Path find(String relative) {
        return findFrom(codeSourceLocation(), relative);
    }

    /**
     * 从"本类所在位置"推出发行根（可测入口）。
     *
     * @param self 本类所在的位置：{@code <root>/bin}（目录）、{@code <root>/lib/x.jar}（jar），
     *             或 {@code null}
     */
    static Path rootOf(Path self) {
        if (self == null) {
            return null;
        }
        Path normalized = self.toAbsolutePath().normalize();
        Path dir = Files.isDirectory(normalized) ? normalized : normalized.getParent();
        if (dir == null) {
            return null;
        }
        Path parent = dir.getParent();
        if (parent == null) {
            return null;
        }
        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
        // bin = 发行包里放 class 的目录；lib = 放依赖 jar 的目录；classes = IDE/Maven 的编译输出。
        // 三者的"根"都在它们的父目录，所以规则是同一条 —— 但必须显式列出，
        // 否则会把任意目录都当成发行根，进而在错误的位置找 proto/（比返回 null 更难查）。
        if ("bin".equals(name) || "lib".equals(name) || "classes".equals(name)) {
            return parent;
        }
        return null;
    }

    /**
     * 可测入口：给定本类位置与相对路径，返回存在的绝对路径或 {@code null}。
     */
    static Path findFrom(Path self, String relative) {
        Path root = rootOf(self);
        if (root == null) {
            return null;
        }
        Path candidate = root.resolve(relative).normalize();
        return Files.exists(candidate) ? candidate : null;
    }

    /**
     * 本类（{@link DistributionLayout}）的 code source 位置。
     * <p>
     * 拿不到（安全管理器拒绝、或不是从文件系统加载）时返回 {@code null} ——
     * 这不是错误路径，调用方会回退到别的定位方式，所以不抛异常。
     */
    private static Path codeSourceLocation() {
        try {
            URL location = DistributionLayout.class.getProtectionDomain().getCodeSource().getLocation();
            if (location == null) {
                return null;
            }
            return Paths.get(location.toURI());
        } catch (Exception e) {
            return null;
        }
    }
}
