package com.zyd.game.tools.protogen;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 协议产物生成 / 校验的入口。
 *
 * <h2>它把「手写两份产物」变成「只写 .proto」</h2>
 * 原来每加一条命令要改三处：{@code .proto}、手工跑 protoc 生成 {@code .ds}、手写
 * {@code mapping/*.xml}。后两步没有编译期检查，漂移的表现是运行期「cmd 查不到类名」
 * 或「协议改了但描述符里没有字段」，都要等第一条请求进来才暴露。
 * 现在两份产物都由本工具从 {@code .proto} 的注释标签推导，{@code --check} 还能在不写盘的情况下
 * 校验「仓库里的产物与 .proto 是否仍一致」，可以挂进任何流水线。
 *
 * <h2>用法</h2>
 * <pre>
 *   java -cp ... com.zyd.game.tools.protogen.ProtoGenMain --platform-root=G:\c5001D_JDK21\game-platform
 *   java -cp ... com.zyd.game.tools.protogen.ProtoGenMain --platform-root=... --check
 * </pre>
 * 需要可视化界面时启动 {@link ProtoGenWebMain}（本类与它共用 {@link ProtoGenPipeline}，
 * 结论与退出码一致）。
 *
 * <p>
 * 退出码：0 成功；1 协议有问题或 {@code --check} 不一致（清单已打印）；2 运行期异常。
 */
public final class ProtoGenMain {

    private static final Set<String> KNOWN_OPTIONS = Set.of("platform-root", "proto-root", "protoc");

    private ProtoGenMain() {
    }

    public static void main(String[] args) {
        int exitCode;
        try {
            exitCode = run(args);
        } catch (Throwable t) {
            System.err.println("proto-gen 执行失败: " + t);
            t.printStackTrace(System.err);
            exitCode = 2;
        }
        System.exit(exitCode);
    }

    static int run(String[] args) throws IOException, InterruptedException {
        Map<String, String> options = new LinkedHashMap<>();
        boolean check = false;
        boolean emitBaseline = false;
        List<ProtoProblem> problems = new ArrayList<>();
        for (String arg : args) {
            if ("--help".equals(arg) || "-h".equals(arg)) {
                printUsage();
                return 0;
            }
            if ("--check".equals(arg)) {
                check = true;
                continue;
            }
            if ("--emit-baseline".equals(arg)) {
                emitBaseline = true;
                continue;
            }
            if (!arg.startsWith("--") || !arg.contains("=")) {
                problems.add(new ProtoProblem("参数", "无法识别的参数（只支持 --key=value、--check 与 --emit-baseline）: "
                        + arg));
                continue;
            }
            int eq = arg.indexOf('=');
            options.put(arg.substring(2, eq), arg.substring(eq + 1));
        }
        if (check && emitBaseline) {
            problems.add(new ProtoProblem("参数", "--check 与 --emit-baseline 不能同时使用"));
        }
        for (String key : options.keySet()) {
            if (!KNOWN_OPTIONS.contains(key)) {
                problems.add(new ProtoProblem("参数", "未知选项: --" + key));
            }
        }
        if (!problems.isEmpty()) {
            return fail(problems);
        }

        Path platformRoot = ProtoGenPipeline.resolvePlatformRoot(options.get("platform-root"),
                options.get("proto-root"), problems);
        if (!problems.isEmpty()) {
            return fail(problems);
        }
        Path protoRoot = options.containsKey("proto-root")
                ? Path.of(options.get("proto-root")).toAbsolutePath().normalize()
                : platformRoot.resolve("proto");
        if (!Files.isDirectory(protoRoot)) {
            problems.add(new ProtoProblem("--proto-root", "协议目录不存在: " + protoRoot));
            return fail(problems);
        }
        Path protoc = ProtocRunner.resolve(options.get("protoc"), problems);
        if (!problems.isEmpty()) {
            return fail(problems);
        }

        ProtoGenPipeline.Mode mode = check ? ProtoGenPipeline.Mode.CHECK
                : (emitBaseline ? ProtoGenPipeline.Mode.EMIT_BASELINE : ProtoGenPipeline.Mode.GENERATE);
        ProtoGenPipeline.Result result = ProtoGenPipeline.run(new ProtoGenPipeline.Options(
                platformRoot, protoRoot, protoc, mode));
        for (String line : result.log) {
            System.out.println("[proto-gen] " + line);
        }
        return result.exitCode;
    }

    private static int fail(List<ProtoProblem> problems) {
        for (ProtoProblem problem : problems) {
            System.out.println("[proto-gen] " + problem);
        }
        System.out.println("[proto-gen] 共 " + problems.size() + " 处问题，未写出任何产物");
        return 1;
    }

    private static void printUsage() {
        System.out.println("用法: ProtoGenMain [选项]");
        System.out.println("  --platform-root=<目录>  game-platform 根（含 pom.xml 与 proto/）；不传则从工作目录向上探测");
        System.out.println("  --proto-root=<目录>     协议目录；不传则用 <platform-root>/proto");
        System.out.println("  --protoc=<可执行文件>   protoc 路径；不传则依次查环境变量 PROTOC、D:/protoc/bin、PATH");
        System.out.println("  --check                 只校验：产物一致 + 字段号基线 + cmd 号段表登记，不写盘");
        System.out.println("  --emit-baseline         重写 proto/baseline/field-numbers.txt（S3 基线刷新，仅阶段三经审批后使用）");
        System.out.println("  --help                  打印本说明");
        System.out.println();
        System.out.println("可视化界面：用 ProtoGenWebMain（或双击 proto-gen-web.cmd），默认 http://127.0.0.1:8767/");
        System.out.println("运行模式不变：命令行仍然是上面这几条，网页只是把同一套校验/生成结果展示出来。");
        System.out.println();
        System.out.println("协议写法：在顶层 message 的上一行写 // @req <cmd> 说明、// @resp <cmd> 说明、");
        System.out.println("  // @push <cmd> 说明、// @req-oneway <cmd> 说明；文件头可写 // @mapping <文件名.xml>、");
        System.out.println("  // @ds-out <相对 game-platform 根的路径>。详见 game-platform/proto/README.md。");
    }
}
