package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

/** 进程级采集器持有者：默认关闭、安装后可读、可恢复。 */
public class RiskSignalRuntimeTest {

    @After
    public void tearDown() {
        RiskSignalRuntime.uninstall();
    }

    @Test
    public void defaultsToDisabled() {
        RiskSignalRuntime.uninstall();
        assertFalse(RiskSignalRuntime.enabled());
        assertSame(RiskSignalRecorder.disabled().getClass(), RiskSignalRuntime.recorder().getClass());
    }

    @Test
    public void installMakesItReadable() {
        RiskSignalRecorder recorder = RiskSignalRecorder.disabled();
        RiskSignalRuntime.install(recorder);
        assertSame(recorder, RiskSignalRuntime.recorder());
    }

    @Test
    public void installNullRestoresDefault() {
        RiskSignalRuntime.install(null);
        assertFalse(RiskSignalRuntime.enabled());
        assertTrue(RiskSignalRuntime.recorder() != null);
    }
}
