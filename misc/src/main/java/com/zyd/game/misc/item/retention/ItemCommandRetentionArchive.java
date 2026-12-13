package com.zyd.game.misc.item.retention;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

import com.zyd.game.misc.item.retention.ItemCommandRetentionStore.Row;

/**
 * <b>待删命令记录的归档文件（TSV）</b>：在删除之前把行原样写盘，供事后追查。
 *
 * <h2>为什么先写盘再删，而且每批都 flush</h2>
 * 删除是不可逆的。若先把一批行读进内存、删掉、最后才写文件，进程在中间崩溃就同时丢了
 * 「行」和「记录」。这里每批 {@code appendAll} 都会 flush：崩在任意时刻，
 * 文件里至少已经有「已经删掉的那些行」，而没删的行还在库里。
 *
 * <h2>为什么是 TSV</h2>
 * 归档要能直接用 Excel / {@code mysqlimport} 看，且不引入序列化依赖。
 *
 * <p><b>并发</b>：一个实例只应由一个线程写（CLI 是单线程）；文件按时间戳命名，
 * 同一秒内多次打开会自动加后缀，不会互相覆盖。
 */
public final class ItemCommandRetentionArchive implements AutoCloseable {

    /** 表头（列序与 {@link #line} 一致）。 */
    public static final String HEADER = "commandId\tuserId\tpayloadDigest\tresult\tcreatedAtMs";

    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final Path path;

    private final BufferedWriter writer;

    private long rows;

    private ItemCommandRetentionArchive(Path path, BufferedWriter writer) {
        this.path = path;
        this.writer = writer;
    }

    /**
     * 在目录下新建一个归档文件（写表头后返回）。
     *
     * @param directory 归档目录（不存在则创建）
     * @param nowMs     用于文件名的时刻（同一时刻多次调用会得到不同文件）
     */
    public static ItemCommandRetentionArchive open(Path directory, long nowMs) throws IOException {
        Files.createDirectories(directory);
        String stamp = FILE_TIME.format(Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()));
        for (int suffix = 0; ; suffix++) {
            String name = suffix == 0
                    ? "item-command-archive-" + stamp + ".tsv"
                    : "item-command-archive-" + stamp + "-" + suffix + ".tsv";
            Path file = directory.resolve(name);
            try {
                BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                writer.write(HEADER);
                writer.newLine();
                return new ItemCommandRetentionArchive(file, writer);
            } catch (FileAlreadyExistsException e) {
                if (suffix >= 99) {
                    throw new IOException("同一时刻的同名归档文件过多：" + file, e);
                }
            }
        }
    }

    /**
     * 追加一批行并 flush。
     *
     * @param batch 待删的行（调用方随后会按这些行的命令 id 删除）
     */
    public void appendAll(List<Row> batch) throws IOException {
        for (Row row : batch) {
            writer.write(line(row));
            writer.newLine();
            rows++;
        }
        writer.flush();
    }

    /** 归档文件路径。 */
    public Path path() {
        return path;
    }

    /** 已写入的行数（不含表头）。 */
    public long rows() {
        return rows;
    }

    @Override
    public void close() throws IOException {
        writer.close();
    }

    private static String line(Row row) {
        return escape(row.commandId()) + '\t' + row.userId() + '\t' + escape(row.payloadDigest())
                + '\t' + escape(row.result()) + '\t' + row.createdAtMs();
    }

    /**
     * TSV 转义：反斜杠、制表符、换行、回车（先反斜杠，否则会二次转义）。
     */
    static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> builder.append("\\\\");
                case '\t' -> builder.append("\\t");
                case '\n' -> builder.append("\\n");
                case '\r' -> builder.append("\\r");
                default -> builder.append(c);
            }
        }
        return builder.toString();
    }
}
