package com.zyd.game.tools.protogen;

import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 命令行与 Web 界面共用的执行管线：扫描 <code>.proto</code> → protoc 取注释 → 校验 → （校验/生成）。
 *
 * <h2>为什么单独抽出来</h2>
 * 两个入口（{@link ProtoGenMain} 与 {@link ProtoGenWebMain}）必须给出<b>同一份结论</b>：
 * 网页上显示「全部一致」而命令行 <code>--check</code> 报不一致，是最坏的形态 ——
 * 使用者会先信网页，然后把有问题的产物提交上去。所以两者只共用这一份实现，
 * 入口层只负责「参数从哪来、结果打印到哪」。
 *
 * <h2>四种模式</h2>
 * <ul>
 *   <li>{@link Mode#INSPECT}：只解析与校验（不读盘比对、不写盘），供网页加载时展示协议清单；</li>
 *   <li>{@link Mode#CHECK}：解析、校验，再比对磁盘上的产物是否与期望一致；</li>
 *   <li>{@link Mode#GENERATE}：解析、校验后写盘。</li>
 *   <li>{@link Mode#EMIT_BASELINE}：解析、校验后重写字段号基线（S3 门禁的唯一刷新入口，需阶段三审批）。</li>
 * </ul>
 *
 * <p>所有模式都执行同一套校验：标签成对、cmd 重号、{@link ProtoValidator#validateBaseline 字段号基线}
 * 与 {@link ProtoValidator#validateCmdRegistry cmd 号段表登记}（刷新基线的 {@link Mode#EMIT_BASELINE} 除外）。
 * 网页的 {@code /api/check} 与命令行 {@code --check} 因此给出同一结论。
 *
 * <p>
 * 并发：本类无可变静态状态；一次运行只操作传入的目录。网页入口用锁保证同时只有一次运行
 * （同一批产物被两个线程同时写会得到半新半旧的文件）。
 */
final class ProtoGenPipeline {

    private ProtoGenPipeline() {
    }

    /** 运行模式。 */
    enum Mode {
        INSPECT,
        CHECK,
        GENERATE,
        EMIT_BASELINE
    }

    /** 字段号基线在协议目录下的固定位置（S3 门禁）。 */
    static Path baselinePath(Path protoRoot) {
        return protoRoot.resolve("baseline").resolve("field-numbers.txt");
    }

    /** cmd 号段表所在文件。 */
    static Path cmdRegistryFile(Path protoRoot) {
        return protoRoot.resolve("README.md");
    }

    /** 一次运行的输入。 */
    static final class Options {

        final Path platformRoot;

        final Path protoRoot;

        final Path protoc;

        final Mode mode;

        Options(Path platformRoot, Path protoRoot, Path protoc, Mode mode) {
            this.platformRoot = platformRoot;
            this.protoRoot = protoRoot;
            this.protoc = protoc;
            this.mode = mode;
        }
    }

    /** 一次运行的结果：退出码、可读日志、解析出的协议（供网页渲染表格）。 */
    static final class Result {

        final int exitCode;

        final List<String> log;

        final List<ProtoSpec> specs;

        Result(int exitCode, List<String> log, List<ProtoSpec> specs) {
            this.exitCode = exitCode;
            this.log = log;
            this.specs = specs;
        }
    }

    static Result run(Options options) throws IOException, InterruptedException {
        List<String> log = new ArrayList<>();
        List<ProtoProblem> problems = new ArrayList<>();

        List<Path> protoFiles = collectProtoFiles(options.protoRoot);
        if (protoFiles.isEmpty()) {
            problems.add(new ProtoProblem("--proto-root", "目录下没有任何 .proto: " + options.protoRoot));
            return fail(problems, log, new ArrayList<ProtoSpec>());
        }

        log.add("protoc=" + options.protoc);
        log.add("proto-root=" + options.protoRoot);
        log.add("platform-root=" + options.platformRoot);

        List<ProtoSpec> specs = new ArrayList<>();
        List<FileDescriptorSet> raws = new ArrayList<>();
        ProtocRunner runner = new ProtocRunner(options.protoc);
        for (Path protoFile : protoFiles) {
            FileDescriptorSet raw;
            try {
                raw = runner.run(protoFile.getParent(), protoFile.getFileName().toString());
            } catch (IllegalStateException e) {
                problems.add(new ProtoProblem(protoFile.toString(), e.getMessage()));
                continue;
            }
            FileDescriptorProto descriptor = findDescriptor(raw, protoFile.getFileName().toString());
            if (descriptor == null) {
                problems.add(new ProtoProblem(protoFile.toString(),
                        "protoc 产出的描述符集里没有该文件（是不是 --proto_path 与文件名不匹配？）"));
                continue;
            }
            specs.add(ProtoAnnotationParser.parse(protoFile, protoFile.getParent().toAbsolutePath().normalize(),
                    descriptor, problems));
            raws.add(raw);
        }
        if (!problems.isEmpty()) {
            return fail(problems, log, specs);
        }

        ProtoValidator.validate(specs, problems);
        if (options.mode != Mode.EMIT_BASELINE) {
            ProtoValidator.validateBaseline(specs, options.protoRoot, baselinePath(options.protoRoot), problems);
        }
        ProtoValidator.validateCmdRegistry(specs, cmdRegistryFile(options.protoRoot), problems);
        if (!problems.isEmpty()) {
            return fail(problems, log, specs);
        }

        switch (options.mode) {
            case INSPECT:
                log.add("扫描完成：" + specs.size() + " 份协议，共 " + cmdCount(specs)
                        + " 条 cmd（只解析，不比对也不写盘）");
                return new Result(0, log, specs);
            case CHECK:
                return checkAll(specs, raws, options.platformRoot, log);
            case EMIT_BASELINE:
                return emitBaseline(specs, options.protoRoot, log);
            case GENERATE:
            default:
                return writeAll(specs, raws, options.platformRoot, log);
        }
    }

    /** 重写字段号基线（S3 门禁的刷新入口；刷新只在阶段三经审批后执行）。 */
    private static Result emitBaseline(List<ProtoSpec> specs, Path protoRoot, List<String> log) throws IOException {
        Path file = baselinePath(protoRoot);
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Files.writeString(file, ProtoValidator.renderBaseline(specs, protoRoot), java.nio.charset.StandardCharsets.UTF_8);
        log.add("写出字段号基线 " + file + "（" + specs.size() + " 份协议；刷新基线需阶段三审批，勿随手执行）");
        return new Result(0, log, specs);
    }

    private static Result checkAll(List<ProtoSpec> specs, List<FileDescriptorSet> raws, Path platformRoot,
                                   List<String> log) {
        List<String> diffs = new ArrayList<>();
        for (int i = 0; i < specs.size(); i++) {
            ProtoArtifactWriter.Plan plan = ProtoArtifactWriter.plan(specs.get(i), raws.get(i), platformRoot);
            diffs.addAll(ProtoArtifactWriter.check(plan));
        }
        if (!diffs.isEmpty()) {
            for (String diff : diffs) {
                log.add("不一致: " + diff);
            }
            log.add("共 " + diffs.size() + " 处不一致；重新运行不带 --check 的命令即可按 .proto 重新生成");
            return new Result(1, log, specs);
        }
        log.add("全部一致：" + specs.size() + " 份协议的 .ds 与映射均与 .proto 匹配");
        return new Result(0, log, specs);
    }

    private static Result writeAll(List<ProtoSpec> specs, List<FileDescriptorSet> raws, Path platformRoot,
                                   List<String> log) throws IOException {
        for (int i = 0; i < specs.size(); i++) {
            ProtoArtifactWriter.Plan plan = ProtoArtifactWriter.plan(specs.get(i), raws.get(i), platformRoot);
            ProtoArtifactWriter.write(plan);
            log.add("写出 " + plan.dsPath);
            if (plan.mappingPath != null) {
                log.add("写出 " + plan.mappingPath);
            }
        }
        log.add("完成：" + specs.size() + " 份协议，各写出 1 个 .ds"
                + "（其中带 cmd 标签的另出映射 XML；纯 gRPC 协议面只出 .ds）");
        return new Result(0, log, specs);
    }

    private static Result fail(List<ProtoProblem> problems, List<String> log, List<ProtoSpec> specs) {
        for (ProtoProblem problem : problems) {
            log.add(problem.toString());
        }
        log.add("共 " + problems.size() + " 处问题，未写出任何产物");
        return new Result(1, log, specs);
    }

    private static int cmdCount(List<ProtoSpec> specs) {
        int count = 0;
        for (ProtoSpec spec : specs) {
            count += spec.entries.size();
        }
        return count;
    }

    /**
     * 递归收集 <code>.proto</code>，按绝对路径排序。
     * <p>
     * 排序是为了让生成顺序与日志顺序稳定：同一批协议两次运行的输出必须逐行相同，
     * 否则网页上「上一次/这一次」无法对比，命令行 diff 也会出现无意义的行序变化。
     */
    static List<Path> collectProtoFiles(Path protoRoot) throws IOException {
        try (Stream<Path> stream = Files.walk(protoRoot)) {
            return stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".proto"))
                    .map(path -> path.toAbsolutePath().normalize())
                    .sorted()
                    .collect(Collectors.toList());
        }
    }

    static FileDescriptorProto findDescriptor(FileDescriptorSet set, String fileName) {
        for (FileDescriptorProto file : set.getFileList()) {
            if (file.getName().equals(fileName)) {
                return file;
            }
        }
        return set.getFileCount() == 1 ? set.getFile(0) : null;
    }

    /**
     * 解析 <code>--platform-root</code>：显式值优先，其次由 <code>--proto-root</code> 的父目录推断，
     * 最后从工作目录向上探测「同时含 <code>pom.xml</code> 与 <code>proto/</code>」的目录。
     */
    static Path resolvePlatformRoot(String explicit, String protoRootOption, List<ProtoProblem> problems) {
        if (explicit != null && !explicit.isBlank()) {
            Path path = Path.of(explicit).toAbsolutePath().normalize();
            if (!Files.isDirectory(path.resolve("proto"))) {
                problems.add(new ProtoProblem("--platform-root", "该目录下没有 proto/ 子目录: " + path));
                return null;
            }
            return path;
        }
        if (protoRootOption != null && !protoRootOption.isBlank()) {
            Path proto = Path.of(protoRootOption).toAbsolutePath().normalize();
            if ("proto".equals(String.valueOf(proto.getFileName())) && proto.getParent() != null) {
                return proto.getParent();
            }
        }
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (int depth = 0; depth < 8 && dir != null; depth++) {
            if (Files.isDirectory(dir.resolve("proto")) && Files.isRegularFile(dir.resolve("pom.xml"))) {
                return dir;
            }
            Path nested = dir.resolve("game-platform");
            if (Files.isDirectory(nested.resolve("proto")) && Files.isRegularFile(nested.resolve("pom.xml"))) {
                return nested;
            }
            dir = dir.getParent();
        }
        problems.add(new ProtoProblem("--platform-root",
                "无法自动定位 game-platform 根（需要同时含 pom.xml 与 proto/）；请显式传 --platform-root"));
        return null;
    }
}
