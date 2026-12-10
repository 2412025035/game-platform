package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.user.login.LocalRegisterDriver;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/**
 * <b>登录只走引擎 lane</b>（{@link LocalRegisterDriver}），不走外部的 userjob。
 *
 * <h2>为什么需要这条守卫（2026-11-16）</h2>
 * 外部引擎路径已从入口下线，userjob 那块接下来要删。但**删的过程中 userjob 还在代码里**，
 * 于是「登录改回走 userjob」是一件很容易发生的事（改一行 `else` 分支就行），
 * 而它的表现不是报错 —— 是登录直接 NPE（自有引擎没有 userjob 客户端），
 * 或者更糟：某个环境里刚好有客户端，于是登录绕过了 lane 的 FIFO 语义。
 *
 * <p>所以先把「登录只走 lane」变成可执行断言，**再**动删除。
 *
 * <h2>它钉住的三条</h2>
 * <ol>
 *   <li>{@code UserHandler#handleLogin} 的 {@code lane != null} 分支<b>必须</b>调
 *       {@link LocalRegisterDriver#registerOnLane}，且<b>不得</b>出现任何 userjob 标识符；</li>
 *   <li>userjob 只允许出现在 lane 分支<b>之外</b>（今天就是那个 {@code else}，删完变 0 处）；</li>
 *   <li>{@code UserSerialDispatch#post} 里 <b>lane 必须排在 userjob 之前</b> ——
 *       顺序反了会让有会话的用户也去走跨进程投递（多一次 RPC，且离线判定失效）。</li>
 * </ol>
 *
 * <h2>敏感性（1:1）</h2>
 * 2026-11-16（userjob 还在时）把 {@code handleLogin} 的 lane 分支改成
 * {@code MyRequestExecutor.getUserJobClient()...} → {@link #loginLaneBranchUsesOnlyTheLaneDriver()} 红。
 * userjob 删除后仍有效：把分支里的 {@code LocalRegisterDriver.registerOnLane} 换成任意别的调用
 * （或删掉这条投递）同样会让它红 —— 它钉的是「登录必须真的投到会话 lane 上」。
 */
public class UserLoginLaneOnlyTest {

    private static final Path SOURCE_ROOT = Paths.get("src", "main", "java");

    private static final String USER_JOB_MARKERS = "getUserJobClient";

    @Test
    public void loginLaneBranchUsesOnlyTheLaneDriver() throws IOException {
        String laneBranch = blockAfter(userHandlerSource(), "if (lane != null) {");

        assertTrue("登录的 lane 分支必须真的投到会话 lane 上，实际片段：" + laneBranch,
                laneBranch.contains("LocalRegisterDriver.registerOnLane"));
        assertTrue("lane 分支里不得出现 userjob（" + USER_JOB_MARKERS + "）：自有引擎没有 userjob 客户端，"
                        + "走那条就是登录直接失败。实际片段：" + laneBranch,
                !laneBranch.contains(USER_JOB_MARKERS));
        assertTrue("lane 分支里也不得碰 userjob 的管理服务（那是外部引擎的）：" + laneBranch,
                !laneBranch.contains("userJobManagementService"));
    }

    @Test
    public void userJobMayOnlyAppearOutsideTheLaneBranch() throws IOException {
        String source = userHandlerSource();
        String loginBody = methodBody(source, "private void handleLogin(");

        int userJobAt = loginBody.indexOf(USER_JOB_MARKERS);
        int laneAt = loginBody.indexOf("if (lane != null) {");
        assertTrue("handleLogin 里应当有 lane 分支（否则登录根本走不到 lane）", laneAt >= 0);

        if (userJobAt >= 0) {
            assertTrue("userjob 只能出现在 lane 分支之后（今天的 else 分支），"
                            + "出现在之前意味着自有引擎会先走 userjob。loginBody=" + loginBody,
                    userJobAt > laneAt);
        }
        // 出现 0 次（userjob 删完之后）也是合法的 —— 所以这里不断言次数，只断言位置。
    }

    @Test
    public void laneTakesPrecedenceOverUserJobInSerialDispatch() throws IOException {
        String source = read("com/zyd/game/gameserver/user/UserSerialDispatch.java");

        int laneAt = source.indexOf("UserLaneDispatch.post");
        assertTrue("串行投递必须先尝试会话 lane（同一会话 FIFO），实际源码里找不到 UserLaneDispatch.post", laneAt >= 0);

        int userJobAt = source.indexOf("isUserJobClientAvailable");
        if (userJobAt >= 0) {
            assertTrue("lane 必须排在 userjob 之前：顺序反了会让有会话的用户也走跨进程投递（多一次 RPC，"
                            + "且离线判定失效）。laneAt=" + laneAt + " userJobAt=" + userJobAt,
                    laneAt < userJobAt);
        }
    }

    @Test
    public void sourceRootIsWhereWeThinkItIs() {
        assertTrue("找不到源码根 " + SOURCE_ROOT.toAbsolutePath() + "（surefire 的工作目录应当是模块根）",
                Files.isDirectory(SOURCE_ROOT));
    }

    // ===== 源码读取与片段提取 =====

    private static String userHandlerSource() throws IOException {
        return read("com/zyd/game/gameserver/user/UserHandler.java");
    }

    private static String read(String relative) throws IOException {
        Path file = SOURCE_ROOT.resolve(relative);
        if (!Files.isRegularFile(file)) {
            fail("找不到源文件：" + file.toAbsolutePath());
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /** 取 {@code marker} 之后第一个 {@code {} 起、配对闭合的那一段（含花括号）。 */
    private static String blockAfter(String source, String marker) {
        int at = source.indexOf(marker);
        if (at < 0) {
            fail("源码里找不到锚点：" + marker);
        }
        int open = source.indexOf('{', at);
        int close = matchingBrace(source, open);
        return source.substring(open, close + 1);
    }

    /** 取某个方法从签名到方法体结束的整段。 */
    private static String methodBody(String source, String signature) {
        int at = source.indexOf(signature);
        if (at < 0) {
            fail("源码里找不到方法签名：" + signature);
        }
        int open = source.indexOf('{', at);
        int close = matchingBrace(source, open);
        return source.substring(at, close + 1);
    }

    /**
     * 从 {@code open} 开始找配对的 {@code }}。
     *
     * <p><b>跳过字符串与注释</b>：源码里的花括号不一定都是结构 —— 一个字符串里的 {@code "{"}
     * 会让朴素计数错位，而错位后的断言会指向错误的片段（比报错更难查）。
     */
    private static int matchingBrace(String source, int open) {
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '"') {
                i = skipString(source, i);
                continue;
            }
            if (c == '/' && i + 1 < source.length() && source.charAt(i + 1) == '/') {
                int end = source.indexOf('\n', i);
                i = end < 0 ? source.length() - 1 : end;
                continue;
            }
            if (c == '/' && i + 1 < source.length() && source.charAt(i + 1) == '*') {
                int end = source.indexOf("*/", i + 2);
                i = end < 0 ? source.length() - 1 : end + 1;
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        fail("花括号没有配对，起点 " + open + "（源码片段：" + source.substring(open, Math.min(open + 60, source.length())) + "…）");
        return -1;
    }

    private static int skipString(String source, int quoteAt) {
        for (int i = quoteAt + 1; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '"') {
                return i;
            }
        }
        assertEquals("字符串字面量没有闭合，起点 " + quoteAt, source.length() - 1, quoteAt);
        return source.length() - 1;
    }
}
