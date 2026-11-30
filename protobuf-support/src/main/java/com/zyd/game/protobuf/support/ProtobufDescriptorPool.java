package com.zyd.game.protobuf.support;

import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.DescriptorValidationException;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.GenericDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * protobuf <b>描述符池</b>：把 {@code .ds}（{@code FileDescriptorSet}）解析成可用的
 * {@link Descriptor}，按<b>消息全限定名</b>建索引。
 *
 * <h2>它解决什么问题</h2>
 * 本工程不为每个 proto 消息生成 Java 类：服务端拿到的是一条 {@code cmd}，由
 * {@link ProtobufMappingPool} 查出消息全限定名，再由这里查到 {@link Descriptor}，
 * 最后用 {@code DynamicMessage} 动态读写。所以"描述符集有没有加载上"决定了
 * <b>所有</b> CmdPb 消息能不能收发。
 *
 * <h2>两条必须知道的行为（踩过）</h2>
 * <ul>
 *   <li><b>每次 {@code loadFiles} 会整体替换索引</b>：旧条目全部消失。
 *       这与 {@link ProtobufMappingPool} 相反（那边是累积），两者不对称是既成行为 ——
 *       同一个进程里加载第二份协议资源时，先加载的描述符会不见，而映射还在，
 *       症状是"cmd 查得到类名、建消息却报 type not exist"；</li>
 *   <li><b>单个 {@code .ds} 解析失败只记日志，不中断</b>：一次加载通常扫一个目录，
 *       让一个坏文件挡住其余全部协议比"少一部分消息"更糟。失败仍然可见（error 日志 +
 *       使用时抛 {@link ProtobufException} 并带上类名）。</li>
 * </ul>
 *
 * <h2>索引里放了什么</h2>
 * 消息、枚举、扩展、服务都按全限定名进索引（{@link #getGenericDescriptor(String)} 能取到），
 * 其中只有消息能通过 {@link #getDescriptor(String)} 取（其余类型返回 {@code null}）。
 *
 * <p>
 * 并发约定：{@code loadFiles} 用显式 {@link ReentrantLock} 串行化，读路径通过
 * {@code volatile} 换整张表 —— 读到的永远是某一次加载的<b>完整</b>结果，不会看到半张表。
 * 热重载期间到达的请求可能读到旧表或新表，两者都自洽。
 */
public final class ProtobufDescriptorPool {

    /** 进程级单例：引擎与压测端都通过它访问。 */
    public static final ProtobufDescriptorPool instance = new ProtobufDescriptorPool();

    private static final Logger LOG = LoggerFactory.getLogger(ProtobufDescriptorPool.class);

    private volatile Map<String, GenericDescriptor> genericDescriptorMap = Collections.emptyMap();

    /** 串行化 {@link #loadFiles} 的文件解析与整表发布，读路径无锁。 */
    private final ReentrantLock loadLock = new ReentrantLock();

    private ProtobufDescriptorPool() {
    }

    /**
     * 加载描述符集。
     *
     * @param fileNames 可以是<b>目录</b>（递归扫描其中的 {@code .ds}），也可以是具体的 {@code .ds} 文件
     */
    public void loadFiles(String... fileNames) {
        if (fileNames == null) {
            return;
        }
        loadLock.lock();
        try {
            Map<String, FileDescriptorProto> fileDescriptorProtoMap = new HashMap<>();
            Map<String, FileDescriptor> fileDescriptorMap = new HashMap<>();
            Map<String, GenericDescriptor> newGenericDescriptorMap = new HashMap<>();
            for (String fileName : fileNames) {
                collectFileDescriptorProtos(fileName, fileDescriptorProtoMap);
                buildAll(fileDescriptorProtoMap, fileDescriptorMap, newGenericDescriptorMap);
            }
            this.genericDescriptorMap = newGenericDescriptorMap;
        } finally {
            loadLock.unlock();
        }
    }

    private void collectFileDescriptorProtos(String fileName, Map<String, FileDescriptorProto> target) {
        ProtoFiles.forEachFile(new File(fileName), file -> {
            if (!file.getName().endsWith(".ds")) {
                return;
            }
            try (FileInputStream fis = new FileInputStream(file)) {
                FileDescriptorSet fds = FileDescriptorSet.parseFrom(fis);
                for (FileDescriptorProto fdp : fds.getFileList()) {
                    target.put(fdp.getName(), fdp);
                }
            } catch (Throwable t) {
                LOG.error("<ProtobufDescriptorPool> parse file({}) error. path={}", file.getName(),
                        file.getAbsolutePath(), t);
            }
        });
    }

    private void buildAll(Map<String, FileDescriptorProto> fileDescriptorProtoMap,
                          Map<String, FileDescriptor> fileDescriptorMap,
                          Map<String, GenericDescriptor> genericDescriptorMap) {
        // 先取快照再遍历：buildOne 会从 proto 表里删除已处理的项，边遍历边删会抛
        // ConcurrentModificationException（这是旧实现用 toArray 绕开的同一个问题）。
        for (String fileName : fileDescriptorProtoMap.keySet().toArray(new String[0])) {
            try {
                buildOne(fileName, fileDescriptorProtoMap, fileDescriptorMap, genericDescriptorMap);
            } catch (DescriptorValidationException e) {
                LOG.error("<ProtobufDescriptorPool> load file descriptor({}) error. ", fileName, e);
            }
        }
    }

    private void buildOne(String fileName,
                          Map<String, FileDescriptorProto> fileDescriptorProtoMap,
                          Map<String, FileDescriptor> fileDescriptorMap,
                          Map<String, GenericDescriptor> genericDescriptorMap) throws DescriptorValidationException {
        FileDescriptorProto fdp = fileDescriptorProtoMap.get(fileName);
        if (fdp == null) {
            return;
        }
        List<FileDescriptor> dependencyList = new ArrayList<>(fdp.getDependencyCount());
        for (String dependencyFileName : fdp.getDependencyList()) {
            buildOne(dependencyFileName, fileDescriptorProtoMap, fileDescriptorMap, genericDescriptorMap);
            FileDescriptor dependency = fileDescriptorMap.get(dependencyFileName);
            if (dependency != null) {
                dependencyList.add(dependency);
            }
        }
        FileDescriptor fd = FileDescriptor.buildFrom(fdp, dependencyList.toArray(new FileDescriptor[0]));
        indexFileDescriptor(fd, genericDescriptorMap);
        fileDescriptorMap.put(fd.getFullName(), fd);
        fileDescriptorProtoMap.remove(fileName);
    }

    private void indexFileDescriptor(FileDescriptor fd, Map<String, GenericDescriptor> index) {
        for (GenericDescriptor descriptor : fd.getEnumTypes()) {
            index.put(descriptor.getFullName(), descriptor);
        }
        for (GenericDescriptor descriptor : fd.getExtensions()) {
            index.put(descriptor.getFullName(), descriptor);
        }
        for (Descriptor descriptor : fd.getMessageTypes()) {
            indexDescriptor(descriptor, index);
        }
        for (GenericDescriptor descriptor : fd.getServices()) {
            index.put(descriptor.getFullName(), descriptor);
        }
    }

    private void indexDescriptor(Descriptor descriptor, Map<String, GenericDescriptor> index) {
        index.put(descriptor.getFullName(), descriptor);
        for (GenericDescriptor nested : descriptor.getEnumTypes()) {
            index.put(nested.getFullName(), nested);
        }
        for (GenericDescriptor nested : descriptor.getExtensions()) {
            index.put(nested.getFullName(), nested);
        }
        for (Descriptor nested : descriptor.getNestedTypes()) {
            indexDescriptor(nested, index);
        }
    }

    /**
     * 按全限定名取任意描述符（消息 / 枚举 / 扩展 / 服务）。
     *
     * @param name 全限定名，例如 {@code app.cs.user.TestLoginRequest}
     * @return 找不到时返回 {@code null}（不抛异常：调用方常常需要"有就处理"）
     */
    public GenericDescriptor getGenericDescriptor(String name) {
        return genericDescriptorMap.get(name);
    }

    /**
     * 按全限定名取<b>消息</b>描述符。
     *
     * @param name 全限定名
     * @return 找不到、或该名字对应的是枚举/服务时返回 {@code null}
     */
    public Descriptor getDescriptor(String name) {
        GenericDescriptor descriptor = genericDescriptorMap.get(name);
        if (!(descriptor instanceof Descriptor)) {
            return null;
        }
        return (Descriptor) descriptor;
    }
}
