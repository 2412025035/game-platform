package com.zyd.game.gameserver.admin;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.warzone.WarZoneStatus;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.sync.Readiness;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.Optional;

import static org.junit.Assert.*;

/**
 * {@code warzone_status} 的文本契约：<b>未启用 / 已启用 / 查询失败</b>三条分支。
 *
 * <p><b>为什么用子类截获应答</b>：{@code AdminHandler.sendAdminResponse} 不是 final，唯一的理由就是
 * 让用例能截获应答（外部引擎的全局单例在用例里起不来）。这里覆写它，于是本类<b>不需要</b>安装
 * 进程级的 {@code AdminSupport}（那个只允许装一次，{@code AdminDispatchTest} 已经占了）。
 *
 * <p><b>为什么三条都要测</b>：这条命令是「活动起不来时运维敲的第一条」。
 * 未启用被误报成「未发布」、或者网络故障被折成「未发布」，都会让人去等发布，而真正要修的是配置/网络。
 */
public class AdminHandler_WarZoneStatusTest {

    @Test
    public void shouldBeRegisteredInTheDispatcherTable() {
        assertTrue("命令必须真的注册进表里（漏掉一行 put 的表现是 GM 敲命令回 UNSUPPORTED，代码看起来却完全正常）",
                AdminCommandDispatcher.buildTable().containsKey(AdminHandler_WarZoneStatus.COMMAND));
    }

    @Test
    public void shouldReportDisabledWhenNoModuleIsInstalled() {
        Capturing handler = new Capturing(Optional::empty);

        handler.handleEvent(event());

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("必须明确说未启用，实际：" + handler.text, handler.text.contains("warzone.enabled:false"));
        assertTrue("要给出怎么启用，实际：" + handler.text,
                handler.text.contains("com.zyd.game.warzone.gameConfigPath"));
    }

    @Test
    public void shouldRenderRemoteAndLocalState() {
        long now = 1_793_842_898_142L;
        WarZoneSnapshot latest = snapshot(5L, "2026-11-06", now + 86_400_000L, -1L);
        WarZoneSnapshot effective = snapshot(4L, "2026-11-05", now - 86_400_000L, now + 86_400_000L);
        Capturing handler = new Capturing(() -> Optional.of(new FakeStatus("ranking", 17L, latest, effective,
                new Readiness("ranking", now, Readiness.Status.READY, 4L, 5L, ""), 5L, 12L, 1L)));

        handler.handleEvent(event());

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue(handler.text.contains("warzone.enabled:true"));
        assertTrue(handler.text.contains("warzone.purpose:ranking"));
        assertTrue("远端修订号是乐观锁令牌，必须显示，实际：" + handler.text,
                handler.text.contains("warzone.remoteRevision:17"));
        assertTrue("最新版本（可能未生效）要显示，实际：" + handler.text,
                handler.text.contains("warzone.latestVersion:5"));
        assertTrue("此刻生效的版本要显示（它与最新版本可能不同），实际：" + handler.text,
                handler.text.contains("warzone.effectiveVersion:4"));
        assertTrue(handler.text.contains("warzone.latestDigest:digest-v5"));
        assertTrue(handler.text.contains("warzone.localReady:true"));
        assertTrue(handler.text.contains("warzone.localLoadedVersion:5"));
        assertTrue(handler.text.contains("warzone.localRefreshCount:12"));
        assertTrue(handler.text.contains("warzone.localFailedRefreshCount:1"));
        assertFalse("就绪时不该给原因（那是一句没有信息量的 ok）", handler.text.contains("warzone.localReason:"));
    }

    @Test
    public void shouldExplainWhyLocalIsNotReady() {
        long now = 1_793_842_898_142L;
        Capturing handler = new Capturing(() -> Optional.of(new FakeStatus("ranking", 17L,
                snapshot(5L, "2026-11-06", now + 86_400_000L, -1L), null,
                new Readiness("ranking", now, Readiness.Status.NOT_READY_MISSING_VERSION, 0L, 5L,
                        "本地只有未来版本"), 5L, 3L, 0L)));

        handler.handleEvent(event());

        assertTrue("未就绪必须给原因，实际：" + handler.text, handler.text.contains("warzone.localReady:false"));
        assertTrue(handler.text.contains("warzone.localStatus:NOT_READY_MISSING_VERSION"));
        assertTrue("原因要带上（它就是「为什么活动起不来」的答案），实际：" + handler.text,
                handler.text.contains("warzone.localReason:") && handler.text.contains("本地只有未来版本"));
        assertTrue("此刻没有生效版本时写 none，而不是空行", handler.text.contains("warzone.effective:none"));
    }

    @Test
    public void shouldReportQueryFailureAsException() {
        Capturing handler = new Capturing(() -> Optional.of(new WarZoneStatus() {
            @Override
            public String purpose() {
                return "ranking";
            }

            @Override
            public long revision() {
                throw new IllegalStateException("UNAVAILABLE: 连接被拒绝");
            }

            @Override
            public Optional<WarZoneSnapshot> latest() {
                return Optional.empty();
            }

            @Override
            public Optional<WarZoneSnapshot> effectiveAt(long atMs) {
                return Optional.empty();
            }

            @Override
            public Readiness readiness(long atMs) {
                return new Readiness("ranking", atMs, Readiness.Status.NOT_READY_NO_DATA, 0L, 0L, "还没加载");
            }

            @Override
            public long loadedVersion() {
                return 0L;
            }

            @Override
            public long refreshCount() {
                return 0L;
            }

            @Override
            public long failedRefreshCount() {
                return 4L;
            }
        }));

        handler.handleEvent(event());

        assertEquals("传输故障必须是 EXCEPTION，不能折成「未发布」", AdminResultCode.EXCEPTION, handler.resultCode);
        assertTrue("消息里要带原因，实际：" + handler.text, handler.text.contains("连接被拒绝"));
    }

    // ------------------------------------------------------------------ 测试样例

    private static AdminRequestEvent event() {
        Session session = (Session) Proxy.newProxyInstance(AdminHandler_WarZoneStatusTest.class.getClassLoader(),
                new Class<?>[] {Session.class}, (proxy, method, args) -> null);
        return new AdminRequestEvent(session, "gm", AdminHandler_WarZoneStatus.COMMAND, new String[0]);
    }

    /** 截获应答：{@code sendAdminResponse} 不是 final 就是为了这个（见基类注释）。 */
    private static final class Capturing extends AdminHandler_WarZoneStatus {

        private int resultCode = Integer.MIN_VALUE;

        private String text;

        private Capturing(java.util.function.Supplier<Optional<WarZoneStatus>> source) {
            super("test", source);
        }

        @Override
        protected void sendAdminResponse(int resultCode, String resultDescription, Session session) {
            this.resultCode = resultCode;
            this.text = resultDescription;
        }
    }

    private static WarZoneSnapshot snapshot(long version, String periodKey, long fromMs, long toMs) {
        return new WarZoneSnapshot("ranking", periodKey, version, 1L, 1L, fromMs, toMs, java.util.List.of(),
                "digest-v" + version);
    }

    /** 固定值的读面替身（record 不行：{@code latest} / {@code effective} 的类型与接口方法不一致）。 */
    private static final class FakeStatus implements WarZoneStatus {

        private final String purpose;
        private final long remoteRevision;
        private final WarZoneSnapshot latest;
        private final WarZoneSnapshot effective;
        private final Readiness readiness;
        private final long loadedVersion;
        private final long refreshCount;
        private final long failedRefreshCount;

        private FakeStatus(String purpose, long remoteRevision, WarZoneSnapshot latest, WarZoneSnapshot effective,
                           Readiness readiness, long loadedVersion, long refreshCount, long failedRefreshCount) {
            this.purpose = purpose;
            this.remoteRevision = remoteRevision;
            this.latest = latest;
            this.effective = effective;
            this.readiness = readiness;
            this.loadedVersion = loadedVersion;
            this.refreshCount = refreshCount;
            this.failedRefreshCount = failedRefreshCount;
        }

        @Override
        public String purpose() {
            return purpose;
        }

        @Override
        public long revision() {
            return remoteRevision;
        }

        @Override
        public Optional<WarZoneSnapshot> latest() {
            return Optional.ofNullable(latest);
        }

        @Override
        public Optional<WarZoneSnapshot> effectiveAt(long atMs) {
            return Optional.ofNullable(effective);
        }

        @Override
        public Readiness readiness(long atMs) {
            return readiness;
        }

        @Override
        public long loadedVersion() {
            return loadedVersion;
        }

        @Override
        public long refreshCount() {
            return refreshCount;
        }

        @Override
        public long failedRefreshCount() {
            return failedRefreshCount;
        }
    }
}
