package com.zyd.game.windowbench.load;

import com.zyd.game.windowbench.BenchPlan;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 真实业务负载的加载器：把用户写的 {@link LoadSource} 适配器<b>就地编译并加载</b>。
 * <p>
 * 为什么用"用户写适配器"而不是"反射调用业务方法"：
 * <ul>
 *   <li>反射调用只能应付"一个静态方法 + 固定参数表"这一种形态，而真实压测常常是
 *       "先读快照判断、再写、再回读校验"这类多步流程，反射表达不了；</li>
 *   <li>适配器是<b>类型安全</b>的：参数、返回类型编译期就检查，改业务签名时立即报错，
 *       而不是等到运行时才发现方法找不到；</li>
 *   <li>适配器代码只有几行（见模块 README 的模板），且它<b>活在业务侧</b> ——
 *       本次基准不需要认识任何业务类型，也就不会有耦合。</li>
 * </ul>
 * 为了不让人"先写文件再配 classpath 再编译"，本类支持直接给源码文件：
 * 用 JDK 自带的编译器 API 就地编译到临时目录，再用独立类加载器加载
 * （独立加载器是为了不与本次基准自身的类空间冲突）。
 */
public final class AdapterLoader {

    private AdapterLoader() {
    }

    /**
     * 编译（若给的是源码）并实例化适配器。
     *
     * @param adapterClass  已编译好的类名；与 {@code adapterSource} 二选一
     * @param adapterSource 适配器源码路径；给了它就忽略 adapterClass（但类名仍会按包声明推导）
     * @param parentLoader  父加载器（应包含业务服务与 Actor 框架的类）
     */
    public static LoadSource load(String adapterClass, String adapterSource, ClassLoader parentLoader) {
        if (adapterSource != null && !adapterSource.isBlank()) {
            Path compiledRoot = compileSource(Path.of(adapterSource.trim()), parentLoader);
            try (URLClassLoader loader = new URLClassLoader(
                    new URL[]{compiledRoot.toUri().toURL()}, parentLoader)) {
                String resolved = adapterClass != null && !adapterClass.isBlank()
                        ? adapterClass.trim()
                        : deriveClassName(Path.of(adapterSource.trim()), compiledRoot);
                return instantiate(resolved, loader);
            } catch (IOException e) {
                throw new IllegalStateException("加载适配器失败: " + adapterSource, e);
            }
        }
        if (adapterClass == null || adapterClass.isBlank()) {
            throw new IllegalArgumentException("需要 --adapterClass 或 --adapterSource 之一");
        }
        return instantiate(adapterClass.trim(), parentLoader);
    }

    private static LoadSource instantiate(String className, ClassLoader loader) {
        try {
            Class<?> type = Class.forName(className, true, loader);
            if (!LoadSource.class.isAssignableFrom(type)) {
                throw new IllegalStateException(
                        "适配器 " + className + " 没有实现 " + LoadSource.class.getName()
                                + "（请让它 implements LoadSource 并提供无参构造函数）");
            }
            return (LoadSource) type.getDeclaredConstructor().newInstance();
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(
                    "找不到适配器类 " + className + "。请确认它已编译，且其所在目录/业务 jar 在 classpath 上"
                            + "（可用 --classpath 追加：例如 --classpath=<mainserver>/target/classes）", e);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("实例化适配器 " + className + " 失败（需要 public 无参构造函数）", e);
        }
    }

    /**
     * 就地编译源码到临时目录，返回编译产物根目录。
     * <p>
     * classpath 取当前进程的 classpath，因此适配器可以直接 import 业务模块与 Actor 框架。
     */
    private static Path compileSource(Path source, ClassLoader parentLoader) {
        if (!Files.isRegularFile(source)) {
            throw new IllegalArgumentException("适配器源码不存在: " + source);
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("当前 JRE 没有编译器（请用 JDK 运行本工具）");
        }
        try {
            Path outputRoot = Files.createTempDirectory("windowbench-adapter-");
            List<String> options = new ArrayList<>();
            options.add("-d");
            options.add(outputRoot.toString());
            options.add("-encoding");
            options.add("UTF-8");
            String classpath = System.getProperty("java.class.path");
            if (classpath != null && !classpath.isBlank()) {
                options.add("-classpath");
                options.add(classpath);
            }
            // 注意：run 的最后一个形参是可变参数，必须把源文件路径一起放进数组，
            // 否则会变成"数组 + 单个 String"两个实参，编译不过。
            options.add(source.toAbsolutePath().toString());
            int exit = compiler.run(null, null, System.err, options.toArray(new String[0]));
            if (exit != 0) {
                throw new IllegalStateException("适配器编译失败（见上方编译错误）: " + source);
            }
            return outputRoot;
        } catch (IOException e) {
            throw new IllegalStateException("创建适配器编译输出目录失败", e);
        }
    }

    /**
     * 从源码路径推导类名：在编译产物目录里找唯一（或第一个）class 文件。
     * <p>
     * 不用"扫源码里的 package 声明"是因为内层类、注解等都可能有额外文件；
     * 以编译产物为准更可靠 —— 它本来就等价于"编译器认定的类名"。
     *
     * @param source      源码路径（仅用于报错信息）
     * @param compiledRoot 编译产物根目录
     */
    private static String deriveClassName(Path source, Path compiledRoot) {
        try (Stream<Path> stream = Files.walk(compiledRoot)) {
            List<Path> classes = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".class"))
                    .filter(path -> !path.getFileName().toString().contains("$"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
            if (classes.isEmpty()) {
                throw new IllegalStateException("适配器源码没有产出任何 class 文件: " + source);
            }
            if (classes.size() > 1) {
                StringBuilder names = new StringBuilder();
                for (Path path : classes) {
                    names.append(names.length() == 0 ? "" : ", ").append(toClassName(compiledRoot, path));
                }
                throw new IllegalStateException(
                        "适配器源码产出了多个顶层类，无法自动判断用哪个，请显式传 --adapterClass：[" + names + "]");
            }
            return toClassName(compiledRoot, classes.get(0));
        } catch (IOException e) {
            throw new IllegalStateException("扫描适配器编译产物失败: " + compiledRoot, e);
        }
    }

    private static String toClassName(Path root, Path classFile) {
        String relative = root.relativize(classFile).toString().replace(File.separatorChar, '.');
        return relative.substring(0, relative.length() - ".class".length());
    }
}
