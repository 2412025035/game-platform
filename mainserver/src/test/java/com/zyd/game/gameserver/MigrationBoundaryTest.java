package com.zyd.game.gameserver;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 包边界的守卫：本模块<b>不得</b>出现对业务包（{@code zz}）的任何引用。
 *
 * <h2>为什么要有这条</h2>
 * 本模块是 2026-10-28 从既有工程里挑出「基础架构」拆出来的
 * （7949 个 java 里只取 268 个，{@code zz} 包的 7239 个业务文件全部没迁）。
 * 这个边界<b>只存在于人的记忆里</b>，而记忆会漂移：接回某个玩法时最省事的做法就是
 * 「顺手 import 一个 zz 类」，编译能过（如果那个类恰好在别的依赖里），
 * 于是基础架构层慢慢又长回业务 —— 到那时再想拆，代价和这次一样大。
 *
 * <h2>它检查什么（比 import 正则更宽的四类形态）</h2>
 * <ul>
 *   <li>普通 import / 静态 import / 通配 import（{@code import ...zz.*;} 这种旧正则漏掉的形态）；</li>
 *   <li>实际类型依赖：代码里直接写全限定名（{@code ...zz.Foo.class}），没有 import 也算；</li>
 *   <li>业务包声明：文件自己声明在 {@code ...zz} 包下；</li>
 *   <li>反射类名 / 资源路径：字符串里出现完整包名（{@code Class.forName("...zz.Foo")}）。</li>
 * </ul>
 *
 * <h2>它不检查什么</h2>
 * <ul>
 *   <li>基础设施第三方库（{@code utils} / {@code dbconnector} 等）——
 *       它们是「当前依赖」而不是「不该有」，清单在 {@code archive/module-docs/mainserver/external-dependencies.md}；</li>
 *   <li>业务<b>类名</b>（不带包名的短名）：无法与同名架构类区分，只能靠人评审。</li>
 * </ul>
 *
 * <h2>取舍：整份源码按文本扫描，不区分注释与代码</h2>
 * 反射字符串与包声明都在代码里，剥注释再扫会引入「字符串里的双斜杠被当注释」这类误判，
 * 代价大于收益。因此注释里写完整业务包名也会被判违规 —— 需要提及时请写短名。
 * 本文件自身不出现完整包名：前缀是拼接出来的，否则守卫会抓住自己。
 */
public class MigrationBoundaryTest {

    /**
     * 业务包前缀（两种写法：本模块自己的、以及源工程的原始包名）。
     *
     * <p>用拼接构造而不是字面量：本文件会被自己扫描，字面量会让守卫永远失败。
     */
    private static final String[] BUSINESS_PACKAGE_PREFIXES = {
            "com.zyd.game.gameserver" + ".zz",
            "com.legacy.game.pjc5.mainserver" + ".zz",
    };

    /**
     * 源码树里不得出现对业务包的引用（import / 全限定名 / 包声明 / 反射字符串）。
     *
     * <p>失败信息里带「文件:行号 + 片段」，因为只报「有 1 处违规」的话，下一个人还得自己
     * grep 一遍才能定位 —— 而这条用例的意义就是省掉那一步。
     */
    @Test
    public void sourceTreeHasNoBusinessPackageReferences() throws IOException {
        Path srcRoot = Paths.get("src", "main", "java");
        assertTrue("找不到源码根 " + srcRoot.toAbsolutePath() + "（surefire 的工作目录应当是模块根）",
                Files.isDirectory(srcRoot));

        List<String> violations = new ArrayList<String>();
        try (Stream<Path> files = Files.walk(srcRoot)) {
            List<Path> javaFiles = files
                    .filter(p -> p.toString().endsWith(".java"))
                    .collect(Collectors.toList());
            for (Path file : javaFiles) {
                String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                for (String prefix : BUSINESS_PACKAGE_PREFIXES) {
                    int from = 0;
                    while (true) {
                        int at = text.indexOf(prefix, from);
                        if (at < 0) {
                            break;
                        }
                        violations.add(srcRoot.relativize(file) + ":" + lineOf(text, at)
                                + "  " + excerpt(text, at));
                        from = at + prefix.length();
                    }
                }
            }
        }

        if (!violations.isEmpty()) {
            fail("本模块是基础架构层，不得引用业务包 zz（共 " + violations.size() + " 处）。"
                    + "\n处置：要么把这段业务调用标成「业务接入点」删掉"
                    + "（见 archive/module-docs/mainserver/external-dependencies.md 的 1.2 节），"
                    + "\n要么把整个文件退回业务层，等对应玩法自有化后再迁。\n"
                    + String.join("\n", violations));
        }
    }

    /**
     * 守卫自身的能力用例：四类形态都必须被命中，普通业务类名与短名注释不得误报。
     *
     * <p>为什么要测一个「测试」：扫描是手写的 {@code indexOf} 循环，改一行就可能退化成
     * 永远返回「没有违规」—— 那种退化不会有人发现（守卫静默通过，看起来一切正常）。
     * 样例字符串在运行时拼接，不会出现在本文件里，因此不会被上面的扫描命中。
     */
    @Test
    public void detectorFindsAllReferenceForms() {
        String pkg = BUSINESS_PACKAGE_PREFIXES[0];
        String[] mustHit = {
                "import " + pkg + ".Foo;",
                "import static " + pkg + ".Foo.bar;",
                "import " + pkg + ".*;",
                "package " + pkg + ";",
                "class X { Object o = " + pkg + ".Foo.class; }",
                "Class.forName(\"" + pkg + ".Foo\");",
        };
        for (String sample : mustHit) {
            assertTrue("应当命中但没有命中：" + sample, hasBusinessPackageReference(sample));
        }

        assertFalse("同模块的架构包不该被命中",
                hasBusinessPackageReference("import com.zyd.game.gameserver.user.User;"));
        assertFalse("只是提到短名 zz 的注释不该被命中",
                hasBusinessPackageReference("// 原实现调用 zz 的玩法服务"));
    }

    private static boolean hasBusinessPackageReference(String text) {
        for (String prefix : BUSINESS_PACKAGE_PREFIXES) {
            if (text.contains(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static String excerpt(String text, int at) {
        int end = Math.min(text.length(), at + 80);
        return text.substring(at, end).replace('\r', ' ').replace('\n', ' ').trim();
    }

    private static int lineOf(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }
}
