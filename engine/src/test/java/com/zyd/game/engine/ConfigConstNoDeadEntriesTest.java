package com.zyd.game.engine;

import static org.junit.Assert.fail;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.Test;

import com.zyd.game.engine.api.constants.ConfigConst;

/**
 * 守卫：{@link ConfigConst} 里<b>每个 public static 常量都必须有调用点</b>（2026-11-23 加）。
 *
 * <h2>为什么值得一条用例</h2>
 * 这类常量是「看起来能调、其实没人读」的典型：{@code MAX_READ_TIMES_PER_SESSION_ONCE} 这类
 * 名字让人以为改它会影响读循环，而那个读循环早就删了 —— 改它<b>不会有任何效果</b>，
 * 也不会报错。本仓库此前删过 8 个这样的常量（见 {@link ConfigConst} 的类注释）。
 *
 * <h2>判据</h2>
 * 反射取 {@code ConfigConst} 的 public static final 字段，逐个在 {@code game-platform/**}{@code /*.java}
 * 里数引用（<b>排除 {@code ConfigConst.java} 自身</b>）—— 只出现在声明文件里就算零引用。
 *
 * <h2>敏感性（1:1，实测）</h2>
 * 往 {@code ConfigConst} 里加一个<b>没人用</b>的 {@code public static final int} 常量
 * → 本用例红并点名它；删掉后绿。
 *
 * <p><b>本用例的注释里不要写出具体常量名当例子</b>（2026-11-23 实测踩到）：扫描会把这句注释
 * 也算作一次「引用」，于是被举的那个名字永远「有引用」，敏感性验证反而变绿。要举例就描述形状
 * （「一个没人用的 public static final int」），不要写名字。
 *
 * <p><b>不按目录名找根</b>：判据是「{@code pom.xml} + {@code engine/pom.xml} + {@code base-util/pom.xml}」，
 * 检出改名（{@code platform-main}）也照样能跑（与 {@code LegacyXtNamingTest} 同一条口径）。
 */
public class ConfigConstNoDeadEntriesTest {

    @Test
    public void everyConstantHasAReference() throws Exception {
        Path root = findPlatformRoot();
        Path declaration = root.resolve("engine-api").resolve("src").resolve("main").resolve("java")
                .resolve("com").resolve("zyd").resolve("game").resolve("engine").resolve("api")
                .resolve("constants").resolve("ConfigConst.java");
        List<String> sources = readJavaSources(root, declaration);

        List<String> dead = new ArrayList<String>();
        for (Field field : ConfigConst.class.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (!Modifier.isPublic(modifiers) || !Modifier.isStatic(modifiers) || !Modifier.isFinal(modifiers)) {
                continue;
            }
            String name = field.getName();
            Pattern pattern = Pattern.compile("\\b" + Pattern.quote(name) + "\\b");
            int references = 0;
            for (String source : sources) {
                Matcher matcher = pattern.matcher(source);
                while (matcher.find()) {
                    references++;
                }
            }
            if (references == 0) {
                dead.add(name);
            }
        }
        if (!dead.isEmpty()) {
            fail("ConfigConst 里有零引用常量（改它不会有任何效果，而名字会让人以为它在生效）：" + dead
                    + "。要么接上调用点，要么删掉 —— 不要留着「看起来有个旋钮」。");
        }
    }

    /** 读 {@code game-platform/**}{@code /*.java}（跳过 {@code target/} 与声明文件本身）。 */
    private static List<String> readJavaSources(Path root, Path declaration) throws Exception {
        Path skip = declaration.toAbsolutePath().normalize();
        List<String> sources = new ArrayList<String>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                if (!file.getFileName().toString().endsWith(".java")) {
                    continue;
                }
                if (file.toAbsolutePath().normalize().equals(skip)) {
                    continue;
                }
                if (file.toString().replace('\\', '/').contains("/target/")) {
                    continue;
                }
                sources.add(Files.readString(file));
            }
        }
        return sources;
    }

    /** 按结构找 game-platform 根（不按目录名，见类注释）。 */
    private static Path findPlatformRoot() {
        Path cursor = Path.of("").toAbsolutePath();
        for (Path p = cursor; p != null; p = p.getParent()) {
            Path sibling = p.resolve("game-platform");
            if (isPlatformRoot(sibling)) {
                return sibling;
            }
            if (isPlatformRoot(p)) {
                return p;
            }
        }
        throw new IllegalStateException("找不到 game-platform 目录（从 " + cursor + " 往上找都没有"
                + "「pom.xml + engine/pom.xml + base-util/pom.xml」的聚合根）");
    }

    private static boolean isPlatformRoot(Path dir) {
        return Files.isRegularFile(dir.resolve("pom.xml"))
                && Files.isRegularFile(dir.resolve("engine").resolve("pom.xml"))
                && Files.isRegularFile(dir.resolve("base-util").resolve("pom.xml"));
    }
}
