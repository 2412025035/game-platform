package com.zyd.game.gameserver.ops.ddl;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * <b>读 {@code --sql} 指定的脚本</b>：可以是单个文件，也可以是目录（取其中全部 {@code *.sql}）。
 *
 * <h2>为什么目录要按文件名排序</h2>
 * 加列脚本常常有先后依赖（先加列、再加索引）。顺序不稳定会让「同一批脚本跑两次结果不同」，
 * 而 DDL 一旦执行就无法撤回。按文件名升序与 {@code game-platform/db/schema/} 的约定一致
 * （{@code 00-} → {@code 10-} → …）。
 *
 * <h2>为什么一个脚本都没有就失败</h2>
 * 见 {@link DdlPlan#isEmpty()}：静默跑 0 个脚本会被读成「已经建好了」。
 *
 * <p><b>并发</b>：纯静态方法，无状态。
 */
public final class DdlScriptLoader {

    private DdlScriptLoader() {
    }

    /**
     * 读取（文件或目录）。
     *
     * @param path 文件或目录
     * @return 按执行顺序排列的脚本（目录内按文件名升序）
     * @throws IllegalArgumentException 路径不存在、目录里没有 {@code *.sql}
     * @throws UncheckedIOException     读文件失败
     */
    public static List<DdlScript> load(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) {
            throw new IllegalArgumentException("<DdlScriptLoader> 找不到 --sql 路径：" + normalized);
        }
        if (Files.isDirectory(normalized)) {
            return loadDirectory(normalized);
        }
        return List.of(readOne(normalized));
    }

    private static List<DdlScript> loadDirectory(Path directory) {
        List<Path> files = new ArrayList<Path>();
        try (Stream<Path> stream = Files.list(directory)) {
            stream.filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".sql"))
                    .forEach(files::add);
        } catch (IOException e) {
            throw new UncheckedIOException("<DdlScriptLoader> 列目录失败：" + directory, e);
        }
        if (files.isEmpty()) {
            throw new IllegalArgumentException("<DdlScriptLoader> 目录里没有 *.sql：" + directory);
        }
        files.sort((left, right) -> left.getFileName().toString().compareTo(right.getFileName().toString()));
        List<DdlScript> scripts = new ArrayList<DdlScript>(files.size());
        for (Path file : files) {
            scripts.add(readOne(file));
        }
        return List.copyOf(scripts);
    }

    private static DdlScript readOne(Path file) {
        try {
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            // 目标库从文件名解析（<NN>-<target>.<kind>.sql）：脚本里不写 USE。
            return DdlScript.ofFile(file.getFileName().toString(), text);
        } catch (IOException e) {
            throw new UncheckedIOException("<DdlScriptLoader> 读脚本失败：" + file, e);
        }
    }
}
