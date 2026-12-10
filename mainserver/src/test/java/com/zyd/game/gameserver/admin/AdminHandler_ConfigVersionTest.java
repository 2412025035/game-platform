package com.zyd.game.gameserver.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.module.activity.config.GameplayConfigCache;
import com.zyd.game.misc.gameplayconfig.GameplayConfigStore;
import com.zyd.game.misc.gameplayconfig.GameplayConfigVersion;

/**
 * {@code config_version [family]} 的文本契约：<b>未启用 / 没有这一族 / 单族 / 全部</b>。
 *
 * <p><b>为什么「未启用」必须与「0 个族」分开</b>：前者是配置状态（没配库），后者是发布状态
 * （配了库但还没发布过）。折成同一句「0 个族」，运维会去查发布流程，而真正要做的是配那个 {@code -D}。
 */
public class AdminHandler_ConfigVersionTest {

    @Test
    public void shouldBeRegisteredInTheDispatcherTable() {
        assertTrue("命令必须真的注册进表里（漏掉一行 put 的表现是 GM 敲命令回 UNSUPPORTED）",
                AdminCommandDispatcher.buildTable().containsKey(AdminHandler_ConfigVersion.COMMAND));
    }

    @Test
    public void shouldSayDisabledWithHowToEnable() {
        Capturing handler = new Capturing(Optional::empty);

        handler.handleEvent(event());

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("必须明确说没启用，实际：" + handler.text, handler.text.contains("gameplayConfig=disabled"));
        assertTrue("要给出怎么启用（键名），实际：" + handler.text,
                handler.text.contains("com.zyd.game.gameplayConfig.dbProperties"));
    }

    @Test
    public void shouldListEveryFamily() {
        Capturing handler = new Capturing(() -> Optional.of(cache(
                version("reward", 3L), version("drop", 7L))));

        handler.handleEvent(event());

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue(handler.text.contains("gameplayConfig=families=2"));
        assertTrue("每族一行摘要，实际：" + handler.text,
                handler.text.contains("family=reward version=3") && handler.text.contains("family=drop version=7"));
    }

    @Test
    public void shouldShowOneFamilyWhenAsked() {
        Capturing handler = new Capturing(() -> Optional.of(cache(version("reward", 3L))));

        handler.handleEvent(event("reward"));

        assertTrue("单族查询只回那一行，实际：" + handler.text,
                handler.text.contains("family=reward version=3"));
        assertFalse("不要顺手把别的族也列出来", handler.text.contains("family=drop"));
    }

    @Test
    public void shouldExplainUnknownFamilyInsteadOfPrintingNothing() {
        Capturing handler = new Capturing(() -> Optional.of(cache(version("reward", 3L))));

        handler.handleEvent(event("no_such"));

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("要说清是「缓存里没有这一族」，而不是回一个空正文（GM 会以为命令没执行）：" + handler.text,
                handler.text.contains("no_such_family") && handler.text.contains("no_such"));
    }

    @Test
    public void shouldTellThatNothingHasBeenPublishedYet() {
        Capturing handler = new Capturing(() -> Optional.of(cache()));

        handler.handleEvent(event());

        assertTrue("配了库但还没发布过，要给一句可读的说明，实际：" + handler.text,
                handler.text.contains("families=0") && handler.text.contains("还没有任何族发布过"));
    }

    @Test
    public void shouldReportNotInitializedAsExecuteFail() {
        Capturing handler = new Capturing(() -> {
            throw new IllegalStateException("<ConfigCaches> 配置缓存尚未初始化");
        });

        handler.handleEvent(event());

        assertEquals("配置链没起来是故障，不是「没启用」", AdminResultCode.EXECUTE_FAIL, handler.resultCode);
        assertTrue("要说明是没初始化，实际：" + handler.text, handler.text.contains("notInitialized"));
    }

    // ------------------------------------------------------------------ 测试样例

    private static AdminRequestEvent event(String... cmdArgs) {
        Session session = (Session) Proxy.newProxyInstance(AdminHandler_ConfigVersionTest.class.getClassLoader(),
                new Class<?>[] {Session.class}, (proxy, method, args) -> null);
        return new AdminRequestEvent(session, "gm", AdminHandler_ConfigVersion.COMMAND, cmdArgs);
    }

    private static GameplayConfigVersion version(String family, long version) {
        return new GameplayConfigVersion(family, version, "digest-" + version, 2, "gm", "", 1_795_000_000_000L);
    }

    /** 用一个只会返回固定版本的假 store 造出真的 {@link GameplayConfigCache}（不碰库）。 */
    private static GameplayConfigCache cache(GameplayConfigVersion... versions) {
        List<GameplayConfigVersion> list = List.of(versions);
        GameplayConfigStore store = new GameplayConfigStore() {
            @Override
            public List<GameplayConfigVersion> versions() {
                return list;
            }

            @Override
            public Optional<GameplayConfigVersion> version(String family) {
                return list.stream().filter(item -> item.family().equals(family)).findFirst();
            }

            @Override
            public Map<String, String> content(String family, long version) {
                return new LinkedHashMap<String, String>();
            }

            @Override
            public Map<String, String> currentContent(String family) {
                return new LinkedHashMap<String, String>();
            }
        };
        GameplayConfigCache cache = new GameplayConfigCache(store);
        cache.reload();
        return cache;
    }

    /** 截获应答；{@code gameplayConfig()} 可覆写，于是用例不必安装进程单例。 */
    private static final class Capturing extends AdminHandler_ConfigVersion {

        private final java.util.function.Supplier<Optional<GameplayConfigCache>> source;

        private int resultCode = Integer.MIN_VALUE;

        private String text;

        private Capturing(java.util.function.Supplier<Optional<GameplayConfigCache>> source) {
            super("test");
            this.source = source;
        }

        @Override
        Optional<GameplayConfigCache> gameplayConfig() {
            return source.get();
        }

        @Override
        protected void sendAdminResponse(int resultCode, String resultDescription, Session session) {
            if (this.resultCode != Integer.MIN_VALUE) {
                fail("一条命令只能回一条应答");
            }
            this.resultCode = resultCode;
            this.text = resultDescription;
        }
    }
}
