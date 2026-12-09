package com.zyd.game.config.runtime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * <b>快照 zip 的打包/解包</b>：GM 上传、数据库存取、游戏服落盘三处共用同一份实现。
 *
 * <h2>为什么要统一实现</h2>
 * 解包看起来是十行代码，但「拒绝越界条目（zip slip）」这条安全检查一旦漏写，
 * 一个 {@code ../../x} 条目就能把文件写到目标目录之外 —— 而命令是管理员发起的，看起来一切正常。
 * 各写一份必然漂移，所以只留这一份。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用。
 */
public final class SnapshotZip {

    private SnapshotZip() {
    }

    /**
     * 把目录打包成 zip（上传到库时用）。
     *
     * <p>按文件名的字典序写入，并且<b>不写时间戳</b>：同一份目录两次打包必须逐字节相同 ——
     * 否则同一份配置会因为「打包时间不同」得到不同的哈希，快照标识就失去意义。
     *
     * @param dir 目录（必须含 {@code manifest.jsonl} 或由调用方先校验）
     * @return zip 字节
     */
    public static byte[] pack(Path dir) throws IOException {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        java.util.List<Path> files = new java.util.ArrayList<>();
        try (var stream = java.nio.file.Files.walk(dir)) {
            stream.filter(java.nio.file.Files::isRegularFile).forEach(files::add);
        }
        files.sort(java.util.Comparator.comparing(p -> dir.relativize(p).toString()
                .replace('\\', '/')));
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (Path file : files) {
                String name = dir.relativize(file).toString().replace('\\', '/');
                java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry(name);
                // 固定时间戳：见方法注释（确定性优先于「记录打包时刻」）。
                entry.setTime(0L);
                zip.putNextEntry(entry);
                java.nio.file.Files.copy(file, zip);
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /**
     * 解包到目录。目录必须已存在或由调用方创建。
     *
     * @param content zip 字节
     * @param target  目标目录
     * @throws IOException         读失败
     * @throws ConfigTableException 条目路径越界（不允许写到目标目录之外）
     */
    public static void unpack(byte[] content, Path target) throws IOException {
        Path root = target.toAbsolutePath().normalize();
        Files.createDirectories(root);
        try (InputStream bytes = new ByteArrayInputStream(content);
             ZipInputStream in = new ZipInputStream(bytes)) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                Path resolved = root.resolve(entry.getName()).normalize();
                if (!resolved.startsWith(root)) {
                    throw new ConfigTableException("zip 里有越界路径（不允许写到目标目录之外）："
                            + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                    continue;
                }
                Path parent = resolved.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                try (OutputStream out = Files.newOutputStream(resolved)) {
                    in.transferTo(out);
                }
            }
        }
    }
}
