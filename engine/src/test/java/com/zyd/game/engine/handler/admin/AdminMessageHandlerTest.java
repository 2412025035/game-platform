package com.zyd.game.engine.handler.admin;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.base.util.Digests;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.event.EventBus;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.config.EngineConfig;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.ResourceReloadReport;

/**
 * 守住管理通道的两个开关：<b>都由配置驱动，且都 fail-closed</b>。
 *
 * <p>
 * <b>为什么需要它（2026-10-13 修掉的后门 + 两个"配了不生效"）</b>：
 * <ul>
 * <li>superAdmin 的凭据过去是<b>硬编码在源码里的两个 MD5</b>：任何读到源码的人都能拿到一个
 * <b>绕过 IP 白名单与配置文件账号密码</b>、还能执行 {@code shutdown} / {@code reload_*}
 * 的通道。</li>
 * <li>普通 admin 的三个键（{@code AdminAcccessibleIPRegex} / {@code AdminUser} /
 * {@code AdminPassword}）走的是 {@code EngineConfig.getConfigValueByKey} 的字符串 switch，
 * 而那个 switch 里<b>没有这三个 case</b> → 永远返回 {@code null} → 普通 admin <b>永远不可用</b>。
 * 合起来就是"后门永远可用、正门永远不可用"。</li>
 * </ul>
 * 现在两者都由 {@code admin} 配置段（{@code handler.yaml}，可被同名工作区文件覆盖）驱动，
 * 且<b>没配齐就禁用</b>。
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：把 {@code matchesSuperCredentials} 的
 * "未配置 → false" 去掉（即恢复"未配置时用某个内置凭据"）→
 * {@link #unconfiguredDisablesBothChannels} 失败。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；系统属性在 {@link #restore()} 里还原。
 * 这里只<b>构造</b>处理器（不起服务器、不绑端口）。
 */
public class AdminMessageHandlerTest {

    private static final String CONFIG_PATH = SystemPropertyKeys.CONFIG_PATH;
    private static final String WORKSPACE_PATH = SystemPropertyKeys.WORKSPACE_CONFIG_PATH;

    private String originalConfigPath;
    private String originalWorkspacePath;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(CONFIG_PATH);
        originalWorkspacePath = System.getProperty(WORKSPACE_PATH);
    }

    @After
    public void restore() {
        restore(CONFIG_PATH, originalConfigPath);
        restore(WORKSPACE_PATH, originalWorkspacePath);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /** 没配 {@code admin} 段：两个通道都禁用 —— 这是 fail-closed 的核心断言。 */
    @Test
    public void unconfiguredDisablesBothChannels() throws Throwable {
        AdminMessageHandler handler = handlerFrom("messageHandlerFactory:\n  handlers: []\n");

        assertFalse("没配 superAdmin 时必须禁用该通道", handler.isSuperAdminConfigured());
        assertFalse("没配普通 admin 时必须禁用该通道", handler.isAdminConfigured());
        assertFalse("未配置时任何凭据都不是 superAdmin（过去的源码硬编码凭据已移除）",
                handler.matchesSuperCredentials("root", "secret"));
        assertFalse("空凭据同样不通过", handler.matchesSuperCredentials(null, null));
    }

    /** 配齐 superAdmin：只有完全匹配的账号+口令才通过（比对 MD5）。 */
    @Test
    public void configuredSuperAdminMatchesOnlyTheConfiguredCredentials() throws Throwable {
        String userMd5 = Digests.md5UnpaddedHex("gm-root");
        String passwordMd5 = Digests.md5UnpaddedHex("s3cret");
        AdminMessageHandler handler = handlerFrom(adminYaml(null, null, null, userMd5, passwordMd5));

        assertTrue(handler.isSuperAdminConfigured());
        assertTrue("配了就必须真的生效", handler.matchesSuperCredentials("gm-root", "s3cret"));
        assertFalse("账号对、口令错 → 不通过", handler.matchesSuperCredentials("gm-root", "wrong"));
        assertFalse("口令对、账号错 → 不通过", handler.matchesSuperCredentials("other", "s3cret"));
        assertFalse("null 不通过（不能让 NPE 变成一次成功判定）",
                handler.matchesSuperCredentials(null, "s3cret"));
    }

    /** 只配一半（缺口令 MD5）→ 整条通道禁用，而不是"半个凭据也算通过"。 */
    @Test
    public void halfConfiguredSuperAdminIsDisabled() throws Throwable {
        AdminMessageHandler handler = handlerFrom(
                adminYaml(null, null, null, Digests.md5UnpaddedHex("gm-root"), ""));

        assertFalse("superUserMd5 配了但 superPasswordMd5 空 → 整条通道禁用",
                handler.isSuperAdminConfigured());
        assertFalse(handler.matchesSuperCredentials("gm-root", ""));
        assertFalse(handler.matchesSuperCredentials("gm-root", "s3cret"));
    }

    /** 普通 admin 的三个键也必须真的被读到（过去它们走字符串 switch，永远返回 null）。 */
    @Test
    public void configuredOrdinaryAdminIsEnabled() throws Throwable {
        AdminMessageHandler configured = handlerFrom(adminYaml("^10\\.0\\.0\\.1$", "gm", "gm-pass", null, null));
        assertTrue("三个键配齐就必须启用普通 admin", configured.isAdminConfigured());

        AdminMessageHandler missingPassword = handlerFrom(adminYaml("^10\\.0\\.0\\.1$", "gm", "", null, null));
        assertFalse("缺口令 → 普通 admin 禁用（fail-closed）", missingPassword.isAdminConfigured());

        AdminMessageHandler missingIp = handlerFrom(adminYaml("", "gm", "gm-pass", null, null));
        assertFalse("缺 IP 正则 → 普通 admin 禁用", missingIp.isAdminConfigured());
    }

    /** 两个通道互相独立：配了 superAdmin 不影响普通 admin 的开关（反之亦然）。 */
    @Test
    public void theTwoChannelsAreIndependent() throws Throwable {
        AdminMessageHandler superOnly = handlerFrom(
                adminYaml(null, null, null, Digests.md5UnpaddedHex("a"), Digests.md5UnpaddedHex("b")));
        assertTrue(superOnly.isSuperAdminConfigured());
        assertFalse(superOnly.isAdminConfigured());

        AdminMessageHandler adminOnly = handlerFrom(adminYaml("^127\\.0\\.0\\.1$", "gm", "p", null, null));
        assertTrue(adminOnly.isAdminConfigured());
        assertFalse(adminOnly.isSuperAdminConfigured());
    }

    /** 空串与"没配"等价（YAML 里写 {@code user: ""} 不该被当成一个合法账号）。 */
    @Test
    public void blankValuesCountAsNotConfigured() throws Throwable {
        AdminMessageHandler handler = handlerFrom(adminYaml("   ", "  ", "  ", "  ", "  "));

        assertFalse(handler.isAdminConfigured());
        assertFalse(handler.isSuperAdminConfigured());
    }

    /**
     * 生成一份 {@code handler.yaml} 的 {@code admin} 段（{@code admin} 由 {@code handler.yaml} 拥有，
     * 见 {@code config/EngineConfigFile.java}）。
     */
    private static String adminYaml(String ipRegex, String user, String password,
            String superUserMd5, String superPasswordMd5) {
        // 值一律用 YAML 的单引号形式：双引号里 `\.` 是**非法转义**（实测直接 "Failed to load yaml config"），
        // 而单引号里反斜杠是字面量 —— IP 正则必然带反斜杠，所以这里不能图省事用双引号。
        StringBuilder sb = new StringBuilder("admin:\n");
        appendIfSet(sb, "  accessibleIpRegex: '", ipRegex, "'\n");
        appendIfSet(sb, "  user: '", user, "'\n");
        appendIfSet(sb, "  password: '", password, "'\n");
        appendIfSet(sb, "  superUserMd5: '", superUserMd5, "'\n");
        appendIfSet(sb, "  superPasswordMd5: '", superPasswordMd5, "'\n");
        return sb.toString();
    }

    private static void appendIfSet(StringBuilder sb, String prefix, String value, String suffix) {
        if (value != null) {
            sb.append(prefix).append(value).append(suffix);
        }
    }

    /**
     * 用临时配置目录构造一个 {@code AdminMessageHandler}。
     * <p>
     * 构造器是包内可见的，本用例与它同包（{@code handler.admin}），所以能直接调 ——
     * 这也是把用例放在这个包而不是 {@code config} 包的原因。
     * <p>
     * <b>2026-12-08 起不再起引擎</b>（backlog 第 15 条）：过去这里必须
     * {@code new GameServerEngine()} 再把配置跑一遍，原因只是处理器持有整个引擎门面。
     * 现在它只依赖 {@link AdminRuntimeView} —— 配置是真的（读临时 YAML），
     * 其余五项能力用假视图，于是这 6 条断言不再依赖"引擎能否启动"。
     * <p>
     * <b>传给它的内容必须只含 {@code handler.yaml} 拥有的键</b>：2026-10-26 起
     * "放错文件"是启动失败（见 {@code EngineConfig#failOnForeignKeys}）。
     * 本用例只想构造一个"没有 admin 段"的配置，所以写一个 handler.yaml 自己的键即可 ——
     * 原来写的是 {@code tcpServerPort}（属于 engine.yaml），改严之后那条会让启动直接失败。
     */
    private static AdminMessageHandler handlerFrom(String handlerYaml) throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-admin-base");
        Path workspaceDir = Files.createTempDirectory("engine-admin-workspace");
        Files.writeString(baseDir.resolve("handler.yaml"), handlerYaml, StandardCharsets.UTF_8);
        System.setProperty(CONFIG_PATH, baseDir.toString());
        System.setProperty(WORKSPACE_PATH, workspaceDir.resolve("workspace.yaml").toString());

        EngineConfig config = new EngineConfig();
        config.execute();
        return new AdminMessageHandler((byte) 1, false, serverContext(), runtimeOf(config));
    }

    /** 假视图：只有配置是真的，其余动作记录/忽略（本用例不执行管理命令）。 */
    private static AdminRuntimeView runtimeOf(EngineConfig config) {
        return new AdminRuntimeView() {
            @Override
            public EngineConfig getConfig() {
                return config;
            }

            @Override
            public EventBus getSessionCommonEventBus() {
                return null;
            }

            @Override
            public void closeSession(SessionIdentifier identifier, String reason, int delayMS) {
                throw new AssertionError("本用例不执行管理命令，不应关会话");
            }

            @Override
            public ResourceReloadReport reloadResources() {
                throw new AssertionError("本用例不执行管理命令，不应重载资源");
            }

            @Override
            public void shutdown() {
                throw new AssertionError("本用例不执行管理命令，不应关服");
            }
        };
    }

    /** 只满足 {@code MessageAsynHandler} 的持有要求：本用例不经过处理器执行路径。 */
    private static ServerContext serverContext() {
        return (ServerContext) Proxy.newProxyInstance(AdminMessageHandlerTest.class.getClassLoader(),
                new Class<?>[]{ServerContext.class}, (proxy, method, args) -> {
                    Class<?> returnType = method.getReturnType();
                    if (returnType == boolean.class) {
                        return Boolean.FALSE;
                    }
                    if (returnType == int.class) {
                        return 0;
                    }
                    if (returnType == long.class) {
                        return 0L;
                    }
                    return null;
                });
    }
}
