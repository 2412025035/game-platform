package com.zyd.game.gameserver.user;

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.Test;

/**
 * <b>分片路由的显式性守卫</b>：{@code user} 包的调用点必须把路由传进去，不能调无参重载。
 *
 * <h2>为什么需要一条用例</h2>
 * {@code UserDAO} / {@code AccountDAO} 同时提供「带路由」与「不带路由」两套方法。
 * 不带路由的那套在方法体里现建默认路由 —— 行为等价，但读代码的人看不到「这里换了一个库」，
 * 而分片代码最难排查的正是「这条 SQL 到底去了哪」。迁移过的调用点如果再被改回无参形式，
 * 编译不会失败、用例也不会红（行为完全一样），所以只能靠这条静态检查守住。
 *
 * <h2>扫描范围</h2>
 * 只扫 {@code src/main/java/.../gameserver/user} 下的生产代码，且<b>排除两个 DAO 定义文件自身</b>
 * —— 它们内部的无参方法就是「委托到带路由版本」，那是本守卫要保留的兼容入口。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code UserData.getUserData} 里的
 * {@code UserDAO.selectUserData(UserDAO.userDataCatalog(), id)} 改回
 * {@code UserDAO.selectUserData(id)} → {@link #callSitesPassTheRouterExplicitly()} 红。
 */
public class ShardRoutingExplicitnessTest {

    /** 受检目录（相对模块根）。 */
    private static final String SCAN_DIR = "src/main/java/com/zyd/game/gameserver/user";

    /** DAO 定义文件：它们内部的无参方法就是兼容入口，不参与检查。 */
    private static final List<String> EXEMPT_FILES = List.of("UserDAO.java", "AccountDAO.java");

    /** 必须显式传路由的调用（前缀即「DAO.方法名(」）。 */
    private static final List<String> GUARDED_CALLS = List.of(
            "UserDAO.selectUserData(",
            "UserDAO.selectUserDatas(",
            "UserDAO.updateUserData(",
            "UserDAO.updateUserDate(",
            "UserDAO.insertUserData(",
            "UserDAO.insertUserDataIgnore(",
            "AccountDAO.selectAccount(",
            "AccountDAO.updateAccountData(",
            "AccountDAO.insertAccountData(",
            "AccountDAO.insertAccount2Zone(",
            "AccountDAO.selectZoneIdUserIdByAccountZone(",
            "AccountDAO.selectIdCard(",
            "AccountDAO.insertIdCard(",
            "AccountDAO.selectFacilityId(");

    /** 允许出现在第一个实参位置的路由表达式。 */
    private static final List<String> ROUTER_PREFIXES = List.of(
            "UserDAO.userDataCatalog()",
            "AccountDAO.router()");

    @Test
    public void callSitesPassTheRouterExplicitly() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path file : sources()) {
            if (EXEMPT_FILES.contains(file.getFileName().toString())) {
                continue;
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            for (String call : GUARDED_CALLS) {
                int from = 0;
                while (true) {
                    int at = text.indexOf(call, from);
                    if (at < 0) {
                        break;
                    }
                    from = at + call.length();
                    String rest = text.substring(from);
                    if (startsWithAny(stripLeadingWhitespace(rest), ROUTER_PREFIXES)) {
                        continue;
                    }
                    violations.add(file.getFileName() + "：" + call + "… 没有显式传路由（"
                            + snippet(rest) + "）");
                }
            }
        }

        assertTrue("这些调用点没有显式传路由，读代码的人看不出「这条 SQL 去了哪个库」，共 "
                + violations.size() + " 处：\n" + String.join("\n", violations)
                + "\n做法：改成带路由的重载，第一个实参传 "
                + String.join(" 或 ", ROUTER_PREFIXES)
                + "（需要注入时传自己的 router/catalog）。", violations.isEmpty());
    }

    private static boolean startsWithAny(String text, List<String> prefixes) {
        for (String prefix : prefixes) {
            if (text.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 去掉行首空白：调用点常把第一个实参换行写，`(` 之后先出现的是缩进。 */
    private static String stripLeadingWhitespace(String text) {
        int i = 0;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return text.substring(i);
    }

    private static String snippet(String rest) {
        String trimmed = rest.replaceAll("\\s+", " ").trim();
        return trimmed.length() <= 40 ? trimmed : trimmed.substring(0, 40) + "…";
    }

    private static List<Path> sources() throws IOException {
        Path dir = moduleRoot().resolve(SCAN_DIR);
        assertTrue("找不到受检目录：" + dir + "（模块根判断错了？）", Files.isDirectory(dir));
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.filter(path -> path.toString().endsWith(".java")).forEach(files::add);
        }
        return files;
    }

    /** 从当前目录向上找模块根（含 {@code pom.xml} 且含 {@code src} 的那一级）。 */
    private static Path moduleRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("pom.xml"))
                    && Files.isDirectory(current.resolve("src"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到模块根（含 pom.xml 与 src 的目录），当前目录="
                + Path.of("").toAbsolutePath());
    }
}
