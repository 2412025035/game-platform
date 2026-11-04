package com.zyd.game.windowbench.tools;

import com.zyd.game.windowbench.AdapterSkeleton;
import com.zyd.game.windowbench.BenchLog;
import com.zyd.game.windowbench.ConsoleEncoding;
import com.zyd.game.windowbench.ModuleLocator;
import com.zyd.game.windowbench.Report;

import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 负载适配器骨架生成器 —— <b>在 IDE 里点 Run 就能用</b>。
 * <p>
 * 为什么做成一个类而不是命令行子命令：日常用法是"写一个新适配器"，
 * 那时需要的是"改几行常量 → 点运行 → 得到文件"，而不是记一长串
 * {@code java -cp ... ClasspathLauncher single template --adapterClass=... --out=...}。
 * 参数直接写在下面的常量里，改完点绿三角即可。
 * <p>
 * 生成位置默认是<b>本模块的源码树</b>（{@code src/main/java/.../windowbench/loads/}）：
 * 这样生成出来的适配器是正式代码，IDE 能直接补全、编译、点运行，
 * 业务方法签名变化也会在编译期报错（而不是拖到运行时）。
 *
 * <h2>怎么用</h2>
 * <ol>
 *   <li>改下面 4 个常量（类名、初始化调用、消息体调用、说明）；</li>
 *   <li>点 Run（或 Debug）；</li>
 *   <li>控制台会打印生成路径与下一步跑基准的命令。</li>
 * </ol>
 * 不确定该调哪个业务方法时，先看 {@code ClasspathLauncher discover --package=...}
 * 的输出（它会把每个 Actor 模块入口的 public static 方法列出来）。
 */
public final class GenerateAdapterSkeleton {

    /**
     * 诊断日志（例如"没找到模块目录、退化为当前目录"这类环境问题）。
     */
    private static final Logger LOG = BenchLog.of(GenerateAdapterSkeleton.class);

    // ======================================================================
    // 改这里 ↓
    // ======================================================================

    /**
     * 生成的适配器类名（含包名）。
     * <p>
     * 放在 {@code windowbench.loads} 下即可 —— 本模块已依赖业务模块，能直接编译。
     */
    private static final String CLASS_NAME = "com.example.MyActorLoad";

    /**
     * {@code prepare} 里执行的初始化（注册模块 + 预热下游连接）。
     * <p>
     * 注册是幂等的；预热是为了避免把"第一次建连"算进服务时长。
     */
    private static final String PREPARE_CALL = "SwornTeamActorModule.bootstrap();";

    /**
     * {@code submit} 里执行的业务调用，<b>必须返回一个 future</b>。
     * <p>
     * 有返回值的业务方法直接 {@code return}；返回 {@code void} 的投两条到同一 actor，
     * 用第二条的 future 当完成信号（{@code MyActorLoad} 就是这么写的，可参考）。
     */
    private static final String BODY_CALL = "return SwornTeamActorModule.snapshot(actorId);";

    /**
     * 写在类注释里的补充说明（业务背景、注意事项）。null 表示不写。
     * <p>
     * 支持多行：用 {@code "\n"} 分隔，每一行都会加上 javadoc 前缀。
     */
    private static final String NOTE = """
            用真实 Sworn 队伍模块作为负载。会写真实数据，请用测试账号/测试库。
            压测目的与前提见 README 第 5 节。""";

    // ======================================================================
    // 改这里 ↑（下面一般不用动）
    // ======================================================================

    /**
     * 生成位置相对模块根的路径前缀。
     */
    private static final String SOURCE_SUBDIR = "src/main/java/";

    private GenerateAdapterSkeleton() {
    }

    public static void main(String[] args) {
        // 与其它入口一致：先统一控制台编码、再装日志。
        ConsoleEncoding.apply();
        BenchLog.init();
        AdapterSkeleton.Spec spec = new AdapterSkeleton.Spec(CLASS_NAME, PREPARE_CALL, BODY_CALL, NOTE);
        Path moduleDir = locateModuleDir();
        Path target = moduleDir.resolve(SOURCE_SUBDIR)
                .resolve(spec.className().replace('.', '/') + ".java");
        try {
            if (Files.exists(target)) {
                Report.line("已存在同名文件，未覆盖： " + target);
                Report.line("如需重新生成，请先删除它（避免覆盖你已经改过的适配器）。");
                return;
            }
            Path written = AdapterSkeleton.write(spec, target);
            printSuccess(written, spec);
        } catch (IOException e) {
            LOG.error("生成失败：{}", e.getMessage());
            System.exit(1);
        }
    }

    private static void printSuccess(Path written, AdapterSkeleton.Spec spec) {
        Report.line("已生成适配器骨架： " + written);
        Report.blank();
        Report.line("下一步：");
        Report.line("  1. 打开它，把 prepare / submit 里的调用换成你的业务逻辑");
        Report.line("     （不确定调哪个方法时，先跑 discover 看模块入口列表）");
        Report.line("  2. 点 Run 跑基准（首选的 IDE 入口）：");
        Report.line("     " + AdapterRunnerHint.DESCRIBE);
        Report.line("     或者命令行：");
        Report.line("     ClasspathLauncher sweep --profile=SWORN \\");
        Report.line("         --adapterClass=" + spec.className() + " \\");
        Report.line("         --actors=2000 --messages=1000000");
        Report.blank();
        Report.line("提示：--adapterSource 仍然可用（临时适配器不必进源码树）；"
                + "两者的区别是：进了源码树就会被编译器检查。");
    }

    /**
     * 定位本模块目录：委托给 {@link ModuleLocator}（按源码标记定位，不按目录名 —— 本副本的目录
     * 叫 {@code windowbench}，原来按 {@code 原版压测工具} 找会退化成「当前目录」）。
     * <p>
     * IDE 运行时工作目录可能是模块目录、也可能是项目根，所以不能写死；
     * 找不到就退化为当前目录（并打印出来，便于发现定位错了）。
     */
    private static Path locateModuleDir() {
        Path moduleDir = ModuleLocator.locate();
        if (!ModuleLocator.isModuleDir(moduleDir)) {
            LOG.warn("未找到模块目录（缺 src/main/java/com/zyd/game/windowbench），"
                    + "改用当前目录：{}（生成位置会落在工作目录下）", moduleDir);
        }
        return moduleDir;
    }

    /**
     * 运行提示文本（避免把"怎么跑"散落在多处）。
     */
    private static final class AdapterRunnerHint {
        private static final String DESCRIBE =
                "在 IDE 里点运行 tools.RunSingle（参数写在常量区），或 ClasspathLauncher single sweep --profile=SWORN --adapterClass=...";
    }
}
