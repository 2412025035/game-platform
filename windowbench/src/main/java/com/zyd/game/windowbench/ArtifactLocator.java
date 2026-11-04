package com.zyd.game.windowbench;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 从当前工作目录逐级向上找「某个相对路径」的<b>单一实现</b>：{@code ProtoAssets} 与
 * {@code ServerWorkspace} 共用（它们原来各写一份，且把上游工程的目录名写死在路径里）。
 *
 * <h2>为什么不用写死的前缀</h2>
 * <p>
 * 要找的东西（proto 产物、游戏服工作区配置）都产生在<b>别的模块</b>里，而"那个模块叫什么"
 * 会变：目录改名、模块搬家、换一个工程接手 —— 每变一次，写死的相对路径就静默失效，
 * 现象是「明明构建过却报找不到产物」。所以这里只认<b>结构</b>：
 * {@code <某模块>/target/generated-sources/...}、{@code <某模块>/src/main/config/...}。
 *
 * <h2>查找顺序</h2>
 * <ol>
 *   <li>当前层 + 相对路径；</li>
 *   <li>当前层的子目录 + 相对路径；</li>
 *   <li>当前层的孙目录 + 相对路径（覆盖「仓库根 → {@code server/} → 某模块」这种布局）；</li>
 *   <li>以上都不中就把当前层换成父目录重来，直到文件系统根。</li>
 * </ol>
 * <p>
 * 向下只看 {@value #MAX_CHILD_DEPTH} 层：再深就不是"模块布局"而是"随便一个深目录"，
 * 命中它的概率低、误命中（拿到别人的同名产物）的代价高。
 *
 * <h2>并发约定</h2>
 * <p>
 * 无状态工具类，只读文件系统；读不到的目录按「没找到」处理，由调用方给出可定位的报错。
 */
public final class ArtifactLocator {

    /** 从每一层往下看几层子目录（2 = 子目录与孙目录）。 */
    private static final int MAX_CHILD_DEPTH = 2;

    private ArtifactLocator() {
    }

    /**
     * 向上查找相对路径。
     *
     * @param relativePath 相对路径（用 {@code /} 分隔即可，{@link Path#resolve} 会按平台处理）
     * @return 命中的绝对路径；找不到返回 {@code null}（由调用方报错并给出覆盖手段）
     */
    public static Path searchUpwards(String relativePath) {
        Path cursor = Paths.get("").toAbsolutePath().normalize();
        while (cursor != null) {
            Path hit = findAtOrBelow(cursor, relativePath);
            if (hit != null) {
                return hit;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    private static Path findAtOrBelow(Path base, String relativePath) {
        Path direct = base.resolve(relativePath);
        if (Files.exists(direct)) {
            return direct.normalize();
        }
        return findUnderChildren(base, relativePath, 1);
    }

    private static Path findUnderChildren(Path dir, String relativePath, int depth) {
        if (depth > MAX_CHILD_DEPTH) {
            return null;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir)) {
            for (Path child : children) {
                if (!Files.isDirectory(child)) {
                    continue;
                }
                Path candidate = child.resolve(relativePath);
                if (Files.exists(candidate)) {
                    return candidate.normalize();
                }
                Path deeper = findUnderChildren(child, relativePath, depth + 1);
                if (deeper != null) {
                    return deeper;
                }
            }
        } catch (IOException e) {
            // 读不了就当没找到：调用方那条"找不到"的报错里会写清试过哪些位置，
            // 在这里抛 IOException 只会把"目录不可读"伪装成"产物不存在"。
        }
        return null;
    }
}
