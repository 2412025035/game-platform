package com.zyd.game.tools.protogen;

import com.google.protobuf.DescriptorProtos.FileDescriptorSet;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 调用本机 {@code protoc} 把一份 {@code .proto} 编成 {@code FileDescriptorSet}。
 *
 * <h2>为什么必须带 --include_source_info</h2>
 * 协议标签写在注释里，只有 {@code --include_source_info} 才会把注释放进描述符的
 * {@code source_code_info}。少了它，解析器拿到的是一份没有注释的描述符 ——
 * 表现是「明明写了 @req，生成出来的映射却是空的」，而 protoc 本身返回 0、没有任何提示。
 *
 * <h2>为什么产物要裁剪 source_code_info 再入库</h2>
 * 描述符里带着注释会让「只改说明文字」也变成二进制变更，于是每次改注释都在 diff 里冒出
 * 一个体积不小的 {@code .ds}。{@link ProtoArtifactWriter} 会先清空 source info 再写盘，
 * 保证 {@code .ds} 只随字段变化。
 *
 * <p>
 * 并发：本类无共享可变状态（只持 protoc 路径），可以按需新建实例。
 */
final class ProtocRunner {

    private final Path protoc;

    ProtocRunner(Path protoc) {
        this.protoc = protoc;
    }

    /**
     * 解析 protoc 位置：显式参数 &gt; 环境变量 {@code PROTOC} &gt; 本机常见安装路径 &gt; PATH 上的 {@code protoc}。
     *
     * @param explicit 命令行 {@code --protoc=<path>} 的值，可为 {@code null}
     * @param problems 问题收集器（显式指定的路径不存在时记一条）
     * @return 可执行文件路径；显式路径不存在时返回 {@code null}
     */
    static Path resolve(String explicit, List<ProtoProblem> problems) {
        if (explicit != null && !explicit.isBlank()) {
            Path path = Path.of(explicit);
            if (!Files.isRegularFile(path)) {
                problems.add(new ProtoProblem("--protoc", "找不到 protoc 可执行文件: " + explicit));
                return null;
            }
            return path;
        }
        String fromEnv = System.getenv("PROTOC");
        if (fromEnv != null && !fromEnv.isBlank() && Files.isRegularFile(Path.of(fromEnv))) {
            return Path.of(fromEnv);
        }
        for (String candidate : new String[]{"D:\\protoc\\bin\\protoc.exe", "C:\\protoc\\bin\\protoc.exe"}) {
            if (Files.isRegularFile(Path.of(candidate))) {
                return Path.of(candidate);
            }
        }
        // 交给操作系统按 PATH 查找；找不到时 ProcessBuilder 会抛 IOException，由调用方转成可见失败。
        return Path.of("protoc");
    }

    /**
     * 编译一份 {@code .proto}。
     *
     * @param protoDir      该协议所在目录（作为 {@code --proto_path}）
     * @param protoFileName 文件名（不是路径），例如 {@code user_messages.proto}
     * @throws IllegalStateException protoc 退出码非 0（消息里带完整命令与它的输出）
     */
    FileDescriptorSet run(Path protoDir, String protoFileName) throws IOException, InterruptedException {
        Path tempFile = Files.createTempFile("proto-gen-", ".ds");
        try {
            List<String> command = new ArrayList<>();
            command.add(protoc.toString());
            command.add("--proto_path=" + protoDir.toAbsolutePath());
            command.add("--include_imports");
            command.add("--include_source_info");
            command.add("--descriptor_set_out=" + tempFile.toAbsolutePath());
            command.add(protoFileName);

            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output;
            try (InputStream in = process.getInputStream()) {
                output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new IllegalStateException("protoc 失败（退出码 " + exitCode + "）："
                        + String.join(" ", command) + System.lineSeparator() + output.trim());
            }
            return FileDescriptorSet.parseFrom(Files.readAllBytes(tempFile));
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }
}
