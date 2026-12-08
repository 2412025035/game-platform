package com.zyd.game.config.export;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * <b>定位 Luban 工程</b>：页面选的目录可能就是这个工程，也可能是它的上级或某个数据文件。
 *
 * <h2>为什么按文件判断</h2>
 * 使用者是在页面上「选一个目录」的，不是填开关。判断依据是 {@code luban.conf} 是否存在 ——
 * 一个可以自解释的事实；选错目录时会得到「找不到 luban.conf」而不是莫名其妙的空列表。
 *
 * <h2>搜索范围</h2>
 * 向上 / 向下最多 {@value #MAX_DEPTH} 层：够覆盖「选平台目录」「选 export 目录」「选 luban 目录」
 * 与「回传的数据文件路径」，又不会误命中仓库别处的同名文件。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用。
 */
public final class StudioBackends {

    /** Luban 工程配置文件名。 */
    public static final String LUBAN_CONF = "luban.conf";

    /** 向上/向下搜索 luban.conf 的最大层数。 */
    private static final int MAX_DEPTH = 3;

    private StudioBackends() {
    }

    /**
     * 为给定目录选择后端。
     *
     * <p>旧描述符路径已删除，这里只返回 Luban 后端；找不到工程时由具体方法报出带路径的错误。
     */
    public static StudioBackend forRoot(Path root) {
        return new LubanStudioService();
    }

    /**
     * 找 Luban 工程配置。
     *
     * @param start 目录或文件
     * @return {@code luban.conf} 的路径；找不到返回 {@code null}
     */
    public static Path findLubanConf(Path start) {
        if (start == null) {
            return null;
        }
        Path absolute = start.toAbsolutePath().normalize();
        if (Files.isRegularFile(absolute)) {
            return findUpward(absolute.getParent());
        }
        return findDownward(absolute, 0);
    }

    /** 给定目录是否是一个 Luban 工程（或包含一个）。 */
    public static boolean isLubanProject(Path root) {
        return findLubanConf(root) != null;
    }

    private static Path findUpward(Path dir) {
        Path current = dir;
        for (int i = 0; i < MAX_DEPTH && current != null; i++) {
            Path candidate = current.resolve(LUBAN_CONF);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        return null;
    }

    private static Path findDownward(Path dir, int depth) {
        if (dir == null || depth > MAX_DEPTH || !Files.isDirectory(dir)) {
            return null;
        }
        Path direct = dir.resolve(LUBAN_CONF);
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> children = stream.filter(Files::isDirectory).sorted().toList();
            for (Path child : children) {
                Path found = findDownward(child, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        } catch (java.io.IOException ignored) {
            // 读不了就当没有：这是「选择后端」的判断，不该因为它让页面起不来。
        }
        return null;
    }
}
