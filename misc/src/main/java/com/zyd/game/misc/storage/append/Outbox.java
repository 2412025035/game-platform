package com.zyd.game.misc.storage.append;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import com.zyd.game.misc.writebehind.SpillFormat;

/**
 * <b>只追加日志的本地溢出缓冲（段式 outbox）</b>：内存队列满了或写库失败时，
 * 把行落到本地文件，等库恢复后自动回放。
 *
 * <h2>为什么需要它</h2>
 * 「队列满了就丢」会让审计缺口永久存在（行里的增量已经不在内存里，无法重建）；
 * 「队列满了就阻塞」会在数据库不可用时把玩家卡住。落到本地文件是第三条路：
 * 不丢、也不卡，代价是降级期间多一次磁盘写。
 *
 * <h2>段式：按段写、按段删</h2>
 * 每个文件是一段（{@code <prefix>-<时间戳>-<序号>.jsonl}），写满换下一段。
 * 回放成功一段就删一段 —— 不重写大文件，也不怕回放到一半崩：删掉的那段已经写进库了
 * （{@link JournalSink} 必须幂等，见其注释）。
 *
 * <h2>两种回放语境</h2>
 * <ul>
 *   <li><b>运行期</b>（库恢复后）：{@link AppendOnlyJournal#flush()} 每个节拍尝试回放最老的段；</li>
 *   <li><b>启动期</b>：构造时扫描目录，{@code pendingRows > 0} 会让注册表继续刷，从而自动回放。</li>
 * </ul>
 *
 * <h2>上限与最后一道</h2>
 * {@link #append(Object)} 在总量超过 {@code maxBytes} 时返回 {@code false}，
 * 由调用方决定阻塞还是失败（{@link JournalOverflowException}）。
 * 到上限前的告警由调用方按 {@link #totalBytes()} 做。
 *
 * <p><b>磁盘安全</b>：每条 {@code append} 都 flush 到操作系统（进程崩溃安全），
 * 不逐条 fsync（掉电可能丢尾部）。要掉电安全就接受 fsync 的代价，那是另一个量级。
 *
 * <p><b>部署要求</b>：目录必须是本地持久卷；不要放 NFS 上做多节点共享 append。
 *
 * <p><b>并发</b>：{@code append} 可能来自业务线程，{@code drain} 来自刷库线程，
 * 两者用 {@link ReentrantLock} 互斥（本仓库禁用 {@code synchronized}）。
 *
 * @param <T> 行类型
 */
public final class Outbox<T> implements AutoCloseable {

    private static final String SUFFIX = ".jsonl";

    private final Path directory;

    private final String prefix;

    private final JournalCodec<T> codec;

    private final long segmentBytes;

    private final long maxBytes;

    private final ReentrantLock lock = new ReentrantLock();

    private BufferedWriter writer;

    private Path currentSegment;

    private long currentSegmentBytes;

    private long pendingRows;

    private long totalBytes;

    private long sequence;

    /**
     * @param directory    段文件目录（本地持久卷）
     * @param prefix       文件名前缀（同一进程的多个 outbox 不能重名）
     * @param codec        行编解码
     * @param segmentBytes 单段上限（字节）
     * @param maxBytes     全部段的上限（字节）；超过后 {@link #append(Object)} 返回 false
     */
    public Outbox(Path directory, String prefix, JournalCodec<T> codec, long segmentBytes, long maxBytes) {
        this.directory = Objects.requireNonNull(directory, "directory 不能为 null");
        if (prefix == null || !prefix.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("前缀只能含字母、数字、点、下划线、减号：「" + prefix + "」");
        }
        this.prefix = prefix;
        this.codec = Objects.requireNonNull(codec, "codec 不能为 null");
        if (segmentBytes <= 0) {
            throw new IllegalArgumentException("segmentBytes 必须为正：" + segmentBytes);
        }
        if (maxBytes < segmentBytes) {
            throw new IllegalArgumentException("maxBytes（" + maxBytes + "）不能小于 segmentBytes（"
                    + segmentBytes + "）：否则一段都写不进去");
        }
        this.segmentBytes = segmentBytes;
        this.maxBytes = maxBytes;
        scanExisting();
    }

    /**
     * 追加一行。
     *
     * @param row 行
     * @return {@code false} = 总量已到上限，没有写入
     * @throws UncheckedIOException 磁盘写失败
     */
    public boolean append(T row) {
        Objects.requireNonNull(row, "row 不能为 null");
        String line = SpillFormat.toJson(codec.encode(row));
        long bytes = line.getBytes(StandardCharsets.UTF_8).length + 1L;
        lock.lock();
        try {
            if (totalBytes + bytes > maxBytes) {
                return false;
            }
            ensureWriter(bytes);
            writer.write(line);
            writer.write('\n');
            // 每条都 flush 到操作系统：进程崩溃时文件里要有它（只在不降级时才会走到这里）。
            writer.flush();
            currentSegmentBytes += bytes;
            totalBytes += bytes;
            pendingRows++;
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException("写 outbox 段文件失败：" + currentSegment, e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 回放最老的段（成功一段删一段）。
     *
     * @param maxRows  本轮最多回放多少行（软上限：一整段超过它时仍会整段回放）
     * @param consumer 接收一批行；抛异常时该段保留、异常继续上抛
     * @return 回放的行数
     */
    public int drain(int maxRows, Consumer<List<T>> consumer) {
        if (maxRows <= 0) {
            throw new IllegalArgumentException("maxRows 必须为正：" + maxRows);
        }
        Objects.requireNonNull(consumer, "consumer 不能为 null");
        lock.lock();
        try {
            // 先把当前写入段收尾：这样它可读、可删，下一次 append 会开新段。
            closeWriter();
            int consumed = 0;
            for (Path segment : listSegments()) {
                if (consumed >= maxRows) {
                    break;
                }
                List<T> rows = readSegment(segment);
                if (rows.isEmpty()) {
                    deleteSegment(segment, 0);
                    continue;
                }
                if (consumed > 0 && consumed + rows.size() > maxRows) {
                    break;
                }
                // 先写库、再删段：consumer 抛异常时文件保留，下一轮重试（写入幂等）。
                consumer.accept(rows);
                deleteSegment(segment, rows.size());
                consumed += rows.size();
            }
            return consumed;
        } finally {
            lock.unlock();
        }
    }

    /** 待回放的行数（启动时扫描一次，之后在内存里维护）。 */
    public long pendingRows() {
        lock.lock();
        try {
            return pendingRows;
        } finally {
            lock.unlock();
        }
    }

    /** 全部段文件的总字节数（告警用）。 */
    public long totalBytes() {
        lock.lock();
        try {
            return totalBytes;
        } finally {
            lock.unlock();
        }
    }

    /** 段文件个数。 */
    public int segments() {
        lock.lock();
        try {
            return listSegments().size();
        } finally {
            lock.unlock();
        }
    }

    /** 收尾（关服/关闭时调用）。 */
    @Override
    public void close() {
        lock.lock();
        try {
            closeWriter();
        } finally {
            lock.unlock();
        }
    }

    private void scanExisting() {
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new UncheckedIOException("创建 outbox 目录失败：" + directory, e);
        }
        for (Path segment : listSegments()) {
            try {
                long lines = 0;
                try (var reader = Files.newBufferedReader(segment, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (!line.isBlank()) {
                            lines++;
                        }
                    }
                }
                pendingRows += lines;
                totalBytes += Files.size(segment);
            } catch (IOException e) {
                throw new UncheckedIOException("扫描 outbox 段文件失败：" + segment, e);
            }
        }
    }

    private void ensureWriter(long nextBytes) throws IOException {
        if (writer != null && currentSegmentBytes + nextBytes <= segmentBytes) {
            return;
        }
        closeWriter();
        Path segment = directory.resolve(String.format("%s-%013d-%06d%s", prefix,
                System.currentTimeMillis(), sequence++, SUFFIX));
        writer = Files.newBufferedWriter(segment, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        currentSegment = segment;
        currentSegmentBytes = 0L;
    }

    private void closeWriter() {
        if (writer == null) {
            return;
        }
        try {
            writer.flush();
            writer.close();
        } catch (IOException e) {
            throw new UncheckedIOException("关闭 outbox 段文件失败：" + currentSegment, e);
        } finally {
            writer = null;
            currentSegment = null;
            currentSegmentBytes = 0L;
        }
    }

    private List<Path> listSegments() {
        List<Path> segments = new ArrayList<>();
        if (!Files.isDirectory(directory)) {
            return segments;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory,
                prefix + "-*" + SUFFIX)) {
            for (Path segment : stream) {
                segments.add(segment);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("列 outbox 段文件失败：" + directory, e);
        }
        segments.sort(Comparator.comparing(path -> path.getFileName().toString()));
        return segments;
    }

    private List<T> readSegment(Path segment) {
        List<T> rows = new ArrayList<>();
        try (var reader = Files.newBufferedReader(segment, StandardCharsets.UTF_8)) {
            String line;
            int lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) {
                    continue;
                }
                try {
                    rows.add(codec.decode(SpillFormat.toMap(line)));
                } catch (RuntimeException e) {
                    // 不删文件：内容读不出来属于要人处理的情况（格式变了/文件损坏）。
                    throw new IllegalStateException(segment + " 第 " + lineNo + " 行无法解码：" + line, e);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("读 outbox 段文件失败：" + segment, e);
        }
        return rows;
    }

    private void deleteSegment(Path segment, int rows) {
        try {
            long size = Files.size(segment);
            Files.delete(segment);
            totalBytes -= size;
            pendingRows -= rows;
        } catch (IOException e) {
            throw new UncheckedIOException("删除 outbox 段文件失败：" + segment, e);
        }
    }
}
