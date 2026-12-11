package com.zyd.game.gameserver.user;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * <b>外部工程的 userjob / RMI 整块已删除，不得回流</b>（2026-11-16 退出清单第 ③ 步）。
 *
 * <h2>它守什么</h2>
 * {@code mainserver/src/main/java} 里任何对 userjob / RMI 包的 import 都算回流
 * （前缀见 {@code FORBIDDEN_IMPORT_PREFIXES}）。这两块是外部引擎路径的请求执行器与
 * 跨进程通道，随旧入口一起退出：
 * <ul>
 *   <li>登录走引擎 lane（{@code LocalRegisterDriver}），不再有 userjob 分支；</li>
 *   <li>跨进程调用由 {@code server-rpc}（gRPC）承担，不再走 kurmi / RMI DTO。</li>
 * </ul>
 *
 * <h2>为什么不是「登记表」了</h2>
 * 2026-11-13 的版本是一张「允许引用 userjob 的文件」登记表。第 ③ 步删完之后登记表应当是空的，
 * 而空登记表的守卫会静默通过 —— 那等于没有守卫。所以改成<b>硬禁止</b>：一处都不允许。
 *
 * <h2>敏感性（1:1）</h2>
 * 在任意 main 源文件里加一行 userjob 包的 import
 * → 本用例报出文件与行号；删掉即绿。
 */
public class UserJobBoundaryTest {

    /**
     * 禁止的前缀（拼接构造：本文件会被自己扫描时也不会命中 —— 虽然当前只扫 {@code src/main}，
     * 但保留这个写法是为了以后把 {@code src/test} 也纳入扫描时不至于自己抓自己）。
     */
    private static final String[] FORBIDDEN_IMPORT_PREFIXES = {
            "import com.legacy.game.pjc5." + "userjob.",
            "import com.legacy.game.pjc5." + "rmi.",
    };

    @Test
    public void mainSourcesMustNotImportUserJobOrRmi() throws IOException {
        List<String> offenders = new ArrayList<String>();
        for (Path source : mainSources()) {
            List<String> lines = Files.readAllLines(source, StandardCharsets.UTF_8);
            for (int index = 0; index < lines.size(); index++) {
                String line = lines.get(index);
                for (String prefix : FORBIDDEN_IMPORT_PREFIXES) {
                    if (line.contains(prefix)) {
                        offenders.add(source.getFileName() + ":" + (index + 1) + "  " + line.trim());
                    }
                }
            }
        }
        if (!offenders.isEmpty()) {
            fail("外部的 userjob / RMI 已于 2026-11-16 随外部引擎路径删除，不得再 import。"
                    + "\n登录请走 LocalRegisterDriver（引擎 lane）；跨进程请用 server-rpc 的 gRPC 命令。"
                    + "\n违规位置：\n" + String.join("\n", offenders));
        }
    }

    /**
     * 守卫自身的能力用例：两种形态都必须被命中。
     *
     * <p>为什么要测一个「测试」：扫描是手写的 {@code contains} 循环，改一行就可能退化成永远返回
     * 「没有违规」—— 那种退化不会有人发现（守卫静默通过，看起来一切正常）。
     */
    @Test
    public void detectorFindsBothImportForms() {
        assertTrue("必须命中 userjob import", matches("import " + FORBIDDEN_IMPORT_PREFIXES[0] + "Foo;"));
        assertTrue("必须命中 rmi import", matches("import " + FORBIDDEN_IMPORT_PREFIXES[1] + "Foo;"));
        assertTrue("不该命中本模块自己的包",
                !matches("import com.zyd.game.gameserver.user.User;"));
    }

    private static boolean matches(String line) {
        for (String prefix : FORBIDDEN_IMPORT_PREFIXES) {
            if (line.contains(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 源根目录：用例既可能从 {@code game-platform/} 跑，也可能从 {@code game-platform/mainserver/} 跑。
     * 只认一种的结果是另一种下整类被静默跳过，而那种现象看起来像「全绿」。
     */
    private static List<Path> mainSources() throws IOException {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = new ArrayList<Path>();
        candidates.add(cwd.resolve("mainserver").resolve("src").resolve("main").resolve("java"));
        candidates.add(cwd.resolve("src").resolve("main").resolve("java"));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isDirectory(normalized)) {
                List<Path> sources = new ArrayList<Path>();
                try (Stream<Path> stream = Files.walk(normalized)) {
                    stream.filter(path -> path.toString().endsWith(".java")).forEach(sources::add);
                }
                if (!sources.isEmpty()) {
                    return sources;
                }
            }
        }
        throw new IllegalStateException("找不到 mainserver 的源根，试过：" + candidates);
    }
}
