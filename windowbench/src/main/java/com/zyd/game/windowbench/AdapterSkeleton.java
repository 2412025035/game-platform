package com.zyd.game.windowbench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 负载适配器骨架的<b>生成器</b>（纯文本拼装，不依赖任何业务类）。
 * <p>
 * 单独成类的原因：生成骨架这件事有两个使用场景，应当共用同一份模板定义 ——
 * <ul>
 *   <li>{@link com.zyd.game.windowbench.tools.GenerateAdapterSkeleton}：
 *       IDE 里点 Run 就能生成（配置写在代码里，不需要记命令行参数）；</li>
 *   <li>命令行 {@code template} 子命令：适合脚本化与流水线。</li>
 * </ul>
 * 两处各写一份模板，迟早会出现"改了一处忘了另一处"。
 * <p>
 * 生成的骨架刻意带够注释：说明契约（future 的完成时刻必须真实）、
 * 以及"业务方法返回 void 时怎么取完成信号"这类最容易踩的坑，
 * 避免用户对着空文件猜 API。
 */
public final class AdapterSkeleton {

    /**
     * 生成骨架所需的全部信息（不可变）。
     *
     * @param className   适配器类名，可带包名（例如 {@code bench.MyActorLoad}）
     * @param prepareCall {@code prepare} 里要执行的初始化调用（注册模块 / 预热连接池）
     * @param bodyCall    {@code submit} 里要执行的业务调用（必须返回一个 future）
     * @param note        写在类注释里的补充说明（业务背景 / 注意事项），可为 null
     */
    public record Spec(String className, String prepareCall, String bodyCall, String note) {

        public Spec {
            if (className == null || className.isBlank()) {
                throw new IllegalArgumentException("className 不能为空");
            }
            if (bodyCall == null || bodyCall.isBlank()) {
                throw new IllegalArgumentException("bodyCall 不能为空（submit 必须返回一个 future）");
            }
        }

        /**
         * 类名里的简单名（去掉包名）。
         */
        public String simpleName() {
            int dot = className.lastIndexOf('.');
            return dot > 0 ? className.substring(dot + 1) : className;
        }

        /**
         * 包声明行（没有包名时为空串）。
         */
        public String packageLine() {
            int dot = className.lastIndexOf('.');
            return dot > 0 ? "package " + className.substring(0, dot) + ";" : "";
        }

        /**
         * 输出文件名（简单名 + .java）。
         */
        public String fileName() {
            return simpleName() + ".java";
        }
    }

    private AdapterSkeleton() {
    }

    /**
     * 生成骨架源码文本。
     */
    public static String render(Spec spec) {
        List<String> lines = new ArrayList<>();
        if (!spec.packageLine().isEmpty()) {
            lines.add(spec.packageLine());
            lines.add("");
        }
        lines.add("import com.zyd.game.windowbench.BenchPlan;");
        lines.add("import com.zyd.game.windowbench.load.LoadSource;");
        lines.add("");
        lines.add("import java.util.concurrent.CompletableFuture;");
        lines.add("");
        lines.add("/**");
        lines.add(" * 真实业务负载适配器（由 windowbench 生成，改成你的业务调用即可）。");
        if (spec.note() != null && !spec.note().isBlank()) {
            for (String noteLine : spec.note().split("\\R")) {
                lines.add(" * " + noteLine);
            }
        }
        lines.add(" * <p>");
        lines.add(" * 契约：{@code submit} 必须返回\"这条消息处理完\"时完成的 future。");
        lines.add(" * 有返回值的业务方法直接 return；返回 void 的业务方法投两条到同一 actor，");
        lines.add(" * 用第二条的 future 当完成信号（同一 actor 串行 ⇒ 第二条完成蕴含第一条完成）。");
        lines.add(" */");
        lines.add("public final class " + spec.simpleName() + " implements LoadSource {");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public void prepare(BenchPlan plan) {");
        lines.add("        // 注册模块（幂等）并预热下游连接：避免把\"第一次建连\"算进服务时长。");
        lines.add("        " + spec.prepareCall());
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public CompletableFuture<?> submit(int index, long actorId) {");
        lines.add("        // actorId 由 --actors 与序号推导；同一 actorId 的消息严格串行执行。");
        lines.add("        // index 是消息序号（0 起），需要负载可复现时用它。");
        lines.add("        " + spec.bodyCall());
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public boolean ownsBody() {");
        lines.add("        // 消息体在业务 actor 内执行，基准无法埋点 ⇒ 只有端到端延迟可用。");
        lines.add("        // 若你的适配器自己包了消息体（像 SyntheticLoad 那样），改成 true 才能拿到服务时长。");
        lines.add("        return false;");
        lines.add("    }");
        lines.add("}");
        return String.join(System.lineSeparator(), lines) + System.lineSeparator();
    }

    /**
     * 把骨架写到文件（UTF-8，父目录自动创建）。
     *
     * @return 实际写入的绝对路径
     */
    public static Path write(Spec spec, Path target) throws IOException {
        Path absolute = target.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(absolute, render(spec), StandardCharsets.UTF_8);
        return absolute;
    }
}
