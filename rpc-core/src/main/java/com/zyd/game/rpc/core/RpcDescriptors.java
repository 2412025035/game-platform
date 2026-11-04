package com.zyd.game.rpc.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;

/**
 * 传输底座：把 classpath 上的 {@code .ds}（protoc 产出的 FileDescriptorSet）读成
 * {@link Descriptors.FileDescriptor}。
 *
 * <p><b>为什么运行期读描述符而不是生成 Java 类</b>：本仓库的构建是离线的（{@code mvn -o}），
 * protoc 与 protoc-gen-grpc-java 不在本地仓库里；而描述符是<b>版本无关</b>的字节，
 * 生成 Java 类会把「protoc 版本」变成构建前置。做法与 protobuf-support 的描述符池一致。
 *
 * <p><b>为什么按 import 顺序递归构建</b>：protobuf 要求先构建被依赖的文件。
 * {@code --include_imports} 会把 import 链一起写进 {@code .ds}，这里按「谁依赖谁」排序后逐个构建 ——
 * 否则 {@code buildFrom} 会因为「找不到依赖的文件描述符」抛 {@code DescriptorValidationException}，
 * 而那条消息只说「依赖不在」，不说该先构建哪个。
 *
 * <p><b>并发</b>：本类无状态；返回的 {@link Descriptors.FileDescriptor} 不可变且线程安全。
 */
public final class RpcDescriptors {

    private RpcDescriptors() {
    }

    /**
     * 加载一个描述符文件。
     *
     * @param resourcePath classpath 资源路径（例如 {@code /rpc/query/query.ds}）
     * @param fileName     {@code .proto} 里的文件名（例如 {@code query.proto}）—— 用来从集合里挑出目标文件
     * @return 该文件的描述符（其依赖已按顺序构建）
     */
    public static Descriptors.FileDescriptor load(String resourcePath, String fileName) {
        DescriptorProtos.FileDescriptorSet set;
        try (InputStream in = RpcDescriptors.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("类路径上找不到 " + resourcePath
                        + "（它由 protoc 生成并放在 src/main/resources 下，命令见模块 README）");
            }
            set = DescriptorProtos.FileDescriptorSet.parseFrom(in);
        } catch (IOException e) {
            throw new UncheckedIOException("读取 " + resourcePath + " 失败", e);
        }

        List<DescriptorProtos.FileDescriptorProto> pending = new ArrayList<>(set.getFileList());
        List<Descriptors.FileDescriptor> built = new ArrayList<>(pending.size());
        while (!pending.isEmpty()) {
            boolean progressed = false;
            for (int i = 0; i < pending.size(); i++) {
                DescriptorProtos.FileDescriptorProto proto = pending.get(i);
                List<Descriptors.FileDescriptor> dependencies = new ArrayList<>();
                boolean ready = true;
                for (String dependencyName : proto.getDependencyList()) {
                    Descriptors.FileDescriptor dependency = findByName(built, dependencyName);
                    if (dependency == null) {
                        ready = false;
                        break;
                    }
                    dependencies.add(dependency);
                }
                if (!ready) {
                    continue;
                }
                built.add(build(proto, dependencies));
                pending.remove(i);
                progressed = true;
                break;
            }
            if (!progressed) {
                throw new IllegalStateException("描述符集合里存在无法解析的 import（循环依赖或缺少文件）："
                        + pending.stream().map(DescriptorProtos.FileDescriptorProto::getName).toList());
            }
        }

        Descriptors.FileDescriptor target = findByName(built, fileName);
        if (target == null) {
            throw new IllegalStateException("描述符集合里没有 " + fileName + "（现有："
                    + built.stream().map(Descriptors.FileDescriptor::getName).toList() + "）");
        }
        return target;
    }

    private static Descriptors.FileDescriptor build(DescriptorProtos.FileDescriptorProto proto,
                                                    List<Descriptors.FileDescriptor> dependencies) {
        try {
            return Descriptors.FileDescriptor.buildFrom(proto,
                    dependencies.toArray(new Descriptors.FileDescriptor[0]));
        } catch (Descriptors.DescriptorValidationException e) {
            throw new IllegalStateException("描述符 " + proto.getName() + " 无法构建", e);
        }
    }

    private static Descriptors.FileDescriptor findByName(List<Descriptors.FileDescriptor> files, String name) {
        for (Descriptors.FileDescriptor file : files) {
            if (file.getName().equals(name)) {
                return file;
            }
        }
        return null;
    }
}