package com.zyd.game.windowbench.discovery;

import com.zyd.game.actor.ModuleActorEntry;

import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 模块发现：扫描 classpath 上继承了 {@link ModuleActorEntry} 的类，列出它们的公开静态方法与模块名。
 * <p>
 * 为什么需要它：写真实业务负载适配器时，第一个问题就是"我该调用哪个类的哪个方法"。
 * 靠翻代码找既慢又容易漏（一个模块可能有好几个入口）。本类直接扫出候选，
 * 输出里带上每个类的 {@code public static} 方法签名 —— 照着写那 5 行适配器即可。
 * <p>
 * 为什么用扫描而不是反射调用：本工具<b>不做</b>反射调用业务方法。
 * 反射只能表达"一个静态方法 + 固定参数表"，而真实压测常是"读快照 → 写 → 回读校验"的多步流程；
 * 而且反射把参数错误推迟到运行时。所以这里是"帮你找到目标 + 你自己写 5 行类型安全的调用"。
 */
public final class ModuleScanner {

    /**
     * 默认扫描的包前缀（缩到这个范围能把扫描时间控制在秒级）。
     */
    private static final String DEFAULT_PACKAGE_PREFIX = "com.zyd.game";

    private ModuleScanner() {
    }

    /**
     * 执行发现并打印结果。
     */
    public static void discover(Map<String, String> options, PrintStream out) {
        String prefix = options.getOrDefault("package", DEFAULT_PACKAGE_PREFIX);
        boolean verbose = options.containsKey("verbose");

        ClassLoader loader = discoveryLoader();
        List<Class<?>> modules = scan(prefix, scanPath(), loader);
        if (modules.isEmpty()) {
            out.println("在包 " + prefix + " 下没有找到继承 " + ModuleActorEntry.class.getSimpleName() + " 的类。");
            out.println("提示：如果业务模块不在当前 classpath 上，请用 --classpath=<模块>/target/classes 追加。");
            out.println("      " + describeScanScope());
            return;
        }

        out.println("找到 " + modules.size() + " 个 Actor 模块入口（包前缀 " + prefix + "）：");
        out.println();
        for (Class<?> module : modules) {
            out.println("模块类 : " + module.getName());
            List<Method> entryMethods = publicStaticMethods(module);
            if (entryMethods.isEmpty()) {
                out.println("         (没有 public static 方法 —— 可能所有入口都在别的常量/工厂里)");
            }
            for (Method method : entryMethods) {
                boolean likelyEntry = likelyEntryMethod(method);
                if (!likelyEntry && !verbose) {
                    continue;
                }
                out.println("   " + (likelyEntry ? "-> " : "   ") + signature(method)
                        + (likelyEntry ? "" : "   (非入口，加 --verbose 才显示)"));
            }
            out.println();
        }
        out.println("下一步：");
        out.println("  1. 挑一个入口方法（上面标 -> 的是候选），生成适配器骨架：");
        out.println("     ClasspathLauncher single template --adapterClass=bench.MyLoad --out=MyLoad.java");
        out.println("  2. 把骨架里的 TODO 换成上面看到的方法调用（返回 CompletableFuture 的直接返回；");
        out.println("     无返回值的用 CompletableFuture.runAsync 包一层）。");
        out.println("  3. 用真实负载跑基准：");
        out.println("     ClasspathLauncher single sweep --adapterSource=MyLoad.java --classpath=<业务模块>/target/classes");
    }

    /**
     * 扫描路径 = 本进程 classpath + 用户追加的 {@code --classpath}。
     * <p>
     * 必须把追加路径也算进来：{@code discover} 在父进程里扫描，而 {@code --classpath}
     * 只影响子进程的启动参数，不加这一句就会出现"我明明传了 classpath 却什么都没扫到"。
     */
    private static String scanPath() {
        String base = System.getProperty("java.class.path", "");
        String extra = System.getProperty("windowbench.extraClasspath");
        if (extra == null || extra.isBlank()) {
            return base;
        }
        return base + java.io.File.pathSeparator + extra;
    }

    /**
     * 发现用的类加载器：把 {@code --classpath} 追加的目录挂上去。
     * <p>
     * 为什么需要它：{@code --classpath} 只是父进程拼给<b>子进程</b>启动参数的，
     * 父进程自己的 app classloader 并不知道这些路径。于是"文件扫到了、类却加载不了"，
     * 表现为"我明明传了 classpath 却什么都没扫到"。这里显式补一个加载器解决。
     */
    private static ClassLoader discoveryLoader() {
        String extra = System.getProperty("windowbench.extraClasspath");
        if (extra == null || extra.isBlank()) {
            return ModuleScanner.class.getClassLoader();
        }
        java.util.List<java.net.URL> urls = new ArrayList<>();
        for (String entry : extra.split(java.io.File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            try {
                Path path = Path.of(entry);
                if (Files.exists(path)) {
                    urls.add(path.toUri().toURL());
                }
            } catch (IOException ignored) {
                // 非法路径跳过：发现是尽力而为的功能，不该因一条坏路径整体失败。
            }
        }
        return urls.isEmpty()
                ? ModuleScanner.class.getClassLoader()
                : new java.net.URLClassLoader(urls.toArray(new java.net.URL[0]), ModuleScanner.class.getClassLoader());
    }

    /**
     * 扫描 classpath 上的目录与 jar，找出目标类型的子类。
     * <p>
     * 只扫<b>目录</b>形式的 classpath 项：本项目用 Maven 构建，业务模块的 {@code target/classes}
     * 就是目录；扫 jar 需要额外解压逻辑而收益很低（被测对象几乎总是当前正在开发的模块）。
     * 这一点会写在提示信息里，避免"为什么没扫到"的困惑。
     */
    static List<Class<?>> scan(String packagePrefix, String classpath, ClassLoader loader) {
        Map<String, Class<?>> found = new LinkedHashMap<>();
        String pathPrefix = packagePrefix.replace('.', '/');
        for (String entry : classpath.split(java.io.File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            Path root = Path.of(entry);
            if (!Files.isDirectory(root)) {
                continue;
            }
            Path base = root.resolve(pathPrefix);
            if (!Files.isDirectory(base)) {
                continue;
            }
            try (Stream<Path> stream = Files.walk(base)) {
                stream.filter(Files::isRegularFile)
                        .filter(path -> path.toString().endsWith(".class"))
                        .filter(path -> !path.getFileName().toString().contains("$"))
                        .forEach(path -> tryRegister(root, path, found, loader));
            } catch (IOException ignored) {
                // 单个 classpath 项扫描失败不该中断整体发现。
            }
        }
        List<Class<?>> result = new ArrayList<>(found.values());
        result.sort(Comparator.comparing(Class::getName));
        return result;
    }

    private static void tryRegister(Path root, Path classFile, Map<String, Class<?>> found, ClassLoader loader) {
        String relative = root.relativize(classFile).toString();
        String className = relative.substring(0, relative.length() - ".class".length())
                .replace(java.io.File.separatorChar, '.');
        try {
            Class<?> type = Class.forName(className, false, loader);
            if (ModuleActorEntry.class.isAssignableFrom(type) && type != ModuleActorEntry.class) {
                found.put(className, type);
            }
        } catch (Throwable ignored) {
            // 类是可选依赖、类初始化失败等都是正常情况，跳过即可。
        }
    }

    /**
     * 列出公开静态方法（按签名排序，保证多次运行输出一致）。
     */
    static List<Method> publicStaticMethods(Class<?> type) {
        List<Method> methods = new ArrayList<>();
        for (Method method : type.getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers()) && Modifier.isStatic(method.getModifiers())
                    && !method.isSynthetic()) {
                methods.add(method);
            }
        }
        methods.sort(Comparator.comparing(Method::getName).thenComparing(Method::toString));
        return methods;
    }

    /**
     * 判断是否像"业务入口"：排除 getter/is 判断/常量访问等噪声。
     * <p>
     * 规则刻意保守：宁可多列（加 --verbose 看全部），也不要把真正的入口藏起来。
     */
    static boolean likelyEntryMethod(Method method) {
        String name = method.getName();
        if (name.equals("values") || name.equals("valueOf") || name.equals("main")) {
            return false;
        }
        if (name.startsWith("get") || name.startsWith("is") || name.startsWith("has")) {
            return false;
        }
        return !method.getReturnType().equals(Void.TYPE) || method.getParameterCount() > 0;
    }

    /**
     * 方法签名文本（参数类型用简单名，便于阅读）。
     */
    static String signature(Method method) {
        StringBuilder sb = new StringBuilder();
        sb.append(simpleName(method.getReturnType())).append(' ').append(method.getName()).append('(');
        Class<?>[] parameters = method.getParameterTypes();
        for (int i = 0; i < parameters.length; i++) {
            sb.append(i == 0 ? "" : ", ").append(simpleName(parameters[i]));
        }
        sb.append(')');
        return sb.toString();
    }

    private static String simpleName(Class<?> type) {
        String name = type.getSimpleName();
        return name.isEmpty() ? type.getName() : name;
    }

    /**
     * 便于外部提示：本工具只扫目录形式的 classpath。
     */
    public static String describeScanScope() {
        return String.format(Locale.ROOT, "只扫描 classpath 上的目录项（不扫 jar），包前缀默认 %s",
                DEFAULT_PACKAGE_PREFIX);
    }
}
