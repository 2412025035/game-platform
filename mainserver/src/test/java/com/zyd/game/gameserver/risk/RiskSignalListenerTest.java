package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSignalIntervalTracker;
import com.zyd.game.risk.RiskSignalResult;
import com.zyd.game.risk.RiskSignalSamplingPolicy;
import com.zyd.game.risk.RiskWhitelist;
import com.zyd.game.risk.WhitelistEntry;
import com.zyd.game.risk.WhitelistTargetType;

/** 信号出口：accountId 从已加载数据取、白名单命中时全采且结论记为 WHITELISTED、异常不外抛。 */
public class RiskSignalListenerTest {

    private List<RiskSignal> written;

    private AppendOnlyJournal<RiskSignal> journal;

    private RiskSignalRecorder recorder;

    @Before
    public void setUp() {
        PlatformWriteModes.ensureRegistered();
        written = new ArrayList<>();
        journal = new AppendOnlyJournal<>("risk_signal_log", batch -> written.addAll(batch),
                RiskSignal.CODEC, 100, 10, null);
        recorder = new RiskSignalRecorder(journal, new RiskSignalIntervalTracker(100),
                RiskSignalSamplingPolicy.all(), () -> 1_000L);
    }

    /** 采集是入队的：断言落库前必须先刷一次。 */
    private void flush() {
        journal.flush();
    }

    @Test
    public void accountIdIsSkippedWhenUserDataIsNotLoaded() {
        RiskSignalListener listener = new RiskSignalListener(() -> recorder, "prod", () -> 1_000L);
        listener.onSignal(session(7L), 7L, "x", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                RiskSignalResult.ALLOWED);
        flush();
        assertEquals(1, written.size());
        assertEquals("拿不到就不再查库，写 0", 0L, written.get(0).accountId());
    }

    @Test
    public void whitelistedRequestIsStillCollectedAndMarked() {
        RiskRuntime.updateWhitelist(new RiskWhitelist(List.of(new WhitelistEntry(
                WhitelistTargetType.USER_ID, "7", "prod", 0L, "tester", "bench"))));
        try {
            RiskSignalListener listener = new RiskSignalListener(() -> recorder, "prod", () -> 1_000L);
            listener.onSignal(session(7L), 7L, "x", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                    RiskSignalResult.ALLOWED);
            flush();
            assertEquals("白名单只免限制、不免采集", 1, written.size());
            assertEquals(RiskSignalResult.WHITELISTED, written.get(0).result());
        } finally {
            RiskRuntime.updateWhitelist(RiskWhitelist.EMPTY);
        }
    }

    @Test
    public void whitelistOfAnotherEnvironmentDoesNotApply() {
        RiskRuntime.updateWhitelist(new RiskWhitelist(List.of(new WhitelistEntry(
                WhitelistTargetType.USER_ID, "7", "test", 0L, "tester", "bench"))));
        try {
            RiskSignalListener listener = new RiskSignalListener(() -> recorder, "prod", () -> 1_000L);
            listener.onSignal(session(7L), 7L, "x", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                    RiskSignalResult.ALLOWED);
            flush();
            assertEquals(RiskSignalResult.ALLOWED, written.get(0).result());
        } finally {
            RiskRuntime.updateWhitelist(RiskWhitelist.EMPTY);
        }
    }

    @Test
    public void expiredWhitelistDoesNotApply() {
        RiskRuntime.updateWhitelist(new RiskWhitelist(List.of(new WhitelistEntry(
                WhitelistTargetType.USER_ID, "7", "prod", 500L, "tester", "bench"))));
        try {
            RiskSignalListener listener = new RiskSignalListener(() -> recorder, "prod", () -> 1_000L);
            listener.onSignal(session(7L), 7L, "x", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                    RiskSignalResult.ALLOWED);
            flush();
            assertEquals("时钟 1000 > 过期 500", RiskSignalResult.ALLOWED, written.get(0).result());
        } finally {
            RiskRuntime.updateWhitelist(RiskWhitelist.EMPTY);
        }
    }

    @Test
    public void disabledRecorderMakesListenerFree() {
        RiskSignalListener listener = new RiskSignalListener(RiskSignalRecorder::disabled, "prod",
                () -> 1_000L);
        listener.onSignal(session(7L), 7L, "x", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                RiskSignalResult.ALLOWED);
        flush();
        assertTrue(written.isEmpty());
    }

    @Test
    public void nullSessionIsTolerated() {
        RiskSignalListener listener = new RiskSignalListener(() -> recorder, "prod", () -> 1_000L);
        listener.onSignal(null, 7L, "x", CommandType.GAMEPLAY, RiskLevel.L0_NORMAL,
                RiskSignalResult.ALLOWED);
        flush();
        assertEquals(1, written.size());
        assertEquals(0L, written.get(0).accountId());
    }

    private static Session session(long userId) {
        User user = (User) Proxy.newProxyInstance(User.class.getClassLoader(), new Class<?>[]{User.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getId")) {
                        return userId;
                    }
                    return null;
                });
        return (Session) Proxy.newProxyInstance(Session.class.getClassLoader(), new Class<?>[]{Session.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getPropValue") && args != null && args[0] == User.class) {
                        return user;
                    }
                    return null;
                });
    }
}
