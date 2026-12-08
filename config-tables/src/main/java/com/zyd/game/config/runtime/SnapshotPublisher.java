package com.zyd.game.config.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * <b>把一份产物快照整体替换到目标目录</b>（发布/热更落盘共用的唯一实现）。
 *
 * <h2>为什么必须是「先 staging、再换」</h2>
 * 直接往目标目录里逐个覆盖，中途失败会留下「一半新一半旧 + 一份新清单」的自相矛盾快照 ——
 * 它<b>能通过哈希校验</b>（清单与文件是自己一致的），但内容是错的。
 * 所以：复制到 {@code <target>.staging-*}，校验清单存在，再「旧目录改名 → 新目录改名 → 删旧目录」。
 *
 * <h2>失败语义</h2>
 * 任一步失败都把旧目录换回去，目标目录要么是<b>完整的新快照</b>、要么是<b>完整的旧快照</b>。
 * 这条由用例守着（{@code SnapshotPublisherTest}）。
 *
 * <h2>为什么放在 config-tables</h2>
 * 三处都要做这件事：管理命令 {@code reload_tables ... persist}、config-studio 的「发布到开发环境」、
 * 将来可能的发布进程。各写一份必然漂移，而漂移的表现是「某条路径的失败处理会丢配置」。
 *
 * <p><b>并发</b>：无状态。同一目标目录的并发发布由调用方串行化；即便并发，
 * 目录改名也不会交错（最后完成的那次生效）。
 */
public final class SnapshotPublisher {

    private SnapshotPublisher() {
    }

    /**
     * 发布：把 {@code source} 的内容整体替换到 {@code target}。
     *
     * @param source 源快照目录（必须含 {@code manifest.jsonl}）
     * @param target 目标目录（可以已存在，也可以不存在）
     * @throws IOException         复制/改名失败（已尽力回滚）
     * @throws ConfigTableException 源目录不是一份快照（缺清单）
     */
    public static void publish(Path source, Path target) throws IOException {
        if (source == null || !Files.isDirectory(source)) {
            throw new IOException("源快照目录不存在：" + source);
        }
        if (!Files.isRegularFile(source.resolve(ConfigManifest.FILE_NAME))) {
            throw new ConfigTableException("源目录不是一份快照（缺 " + ConfigManifest.FILE_NAME
                    + "），拒绝发布：" + source);
        }
        Path parent = target.toAbsolutePath().normalize().getParent();
        if (parent == null) {
            throw new IOException("目标目录没有父目录，无法发布：" + target);
        }
        Files.createDirectories(parent);
        String stamp = Long.toString(System.nanoTime());
        Path staging = parent.resolve(target.getFileName() + ".staging-" + stamp);
        Path backup = parent.resolve(target.getFileName() + ".old-" + stamp);

        deleteRecursively(staging);
        copyDirectory(source, staging);
        if (!Files.isRegularFile(staging.resolve(ConfigManifest.FILE_NAME))) {
            deleteRecursively(staging);
            throw new ConfigTableException("复制后目标里没有清单，拒绝发布：" + staging);
        }

        boolean targetExists = Files.isDirectory(target);
        if (targetExists) {
            Files.move(target, backup);
        }
        try {
            Files.move(staging, target);
        } catch (IOException e) {
            if (targetExists && !Files.isDirectory(target)) {
                Files.move(backup, target);
            }
            deleteRecursively(staging);
            throw e;
        }
        if (targetExists) {
            deleteRecursively(backup);
        }
    }

    /** 递归删除（不存在视为成功）。清理失败不抛：调用方多在 finally/兜底路径上。 */
    public static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // 残留只占磁盘，不影响发布结论。
        }
    }

    private static void copyDirectory(Path source, Path target) throws IOException {
        List<Path> files = new ArrayList<>();
        try (var stream = Files.walk(source)) {
            stream.filter(Files::isRegularFile).forEach(files::add);
        }
        for (Path file : files) {
            Path relative = source.relativize(file);
            Path destination = target.resolve(relative.toString());
            Path parent = destination.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.copy(file, destination,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
