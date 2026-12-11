package com.zyd.game.gameserver.log;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.appconfig.AppConfigEntry;

/**
 * {@link EnvLogLevelBridge} 的三条语义：<b>只认 ENV 的 log.level、RestartRequired 优先、非法值不静默降级</b>。
 *
 * <h2>为什么这三条必须有用例</h2>
 * <ul>
 *   <li><b>只认 ENV</b>：BIZ 的 {@code log.level} 若也生效，改一个业务键会悄悄改掉日志量；</li>
 *   <li><b>RestartRequired 优先</b>：运维在 GM 上标了「要重启」，桥却热更了，下一次真正
 *       需要重启的键会被当成已生效；</li>
 *   <li><b>非法值</b>：log4j 的 {@code Level.toLevel} 对未知值静默退回 DEBUG，这里必须在落级别前挡住。</li>
 * </ul>
 */
public class EnvLogLevelBridgeTest {

    /** 记录写入的级别，不碰真正的 log4j 配置。 */
    private static final class RecordingSetter implements EnvLogLevelBridge.Setter {

        private final List<String> calls = new ArrayList<String>();

        @Override
        public void setLevel(String loggerName, String level) {
            calls.add((loggerName.isEmpty() ? "<root>" : loggerName) + "=" + level);
        }
    }

    private static AppConfigEntry env(String logger, String value, boolean restartRequired) {
        return new AppConfigEntry("dev", AppConfigEntry.Scope.ENV, logger,
                EnvLogLevelBridge.LEVEL_KEY, value, AppConfigEntry.ValueType.STRING,
                restartRequired, "tester", "用例", 1L, 1L);
    }

    private static AppConfigEntry biz(String logger, String value) {
        return new AppConfigEntry("dev", AppConfigEntry.Scope.BIZ, logger,
                EnvLogLevelBridge.LEVEL_KEY, value, AppConfigEntry.ValueType.STRING,
                false, "tester", "用例", 1L, 1L);
    }

    @Test
    public void appliesOnlyEnvLogLevelEntries() {
        RecordingSetter setter = new RecordingSetter();
        EnvLogLevelBridge bridge = new EnvLogLevelBridge(setter);

        EnvLogLevelBridge.Result result = bridge.apply(List.of(
                env("com.zyd.game.engine", "debug", false),
                biz("com.zyd.game.gameserver", "TRACE"),
                env("com.zyd.game.other", "INFO", false)), true);

        assertEquals(2, result.applied());
        assertEquals(List.of("com.zyd.game.engine=DEBUG", "com.zyd.game.other=INFO"), setter.calls);
    }

    @Test
    public void restartRequiredWinsOverHotReload() {
        RecordingSetter setter = new RecordingSetter();
        EnvLogLevelBridge bridge = new EnvLogLevelBridge(setter);

        EnvLogLevelBridge.Result result = bridge.apply(List.of(env("", "ERROR", true)), true);

        assertEquals(0, result.applied());
        assertEquals(1, result.skippedRestartRequired());
        assertTrue(setter.calls.isEmpty());
    }

    @Test
    public void invalidLevelFailsFastWhenAsked() {
        EnvLogLevelBridge bridge = new EnvLogLevelBridge(new RecordingSetter());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> bridge.apply(List.of(env("com.zyd.game.engine", "DEBG", false)), true));
        assertTrue(e.getMessage(), e.getMessage().contains("com.zyd.game.engine"));
    }

    @Test
    public void invalidLevelIsSkippedAndKeepsCurrentWhenNotFailFast() {
        RecordingSetter setter = new RecordingSetter();
        EnvLogLevelBridge bridge = new EnvLogLevelBridge(setter);

        EnvLogLevelBridge.Result result = bridge.apply(List.of(env("com.zyd.game.engine", "DEBG", false)), false);

        assertEquals(0, result.applied());
        assertEquals(1, result.skippedInvalid());
        assertTrue(setter.calls.isEmpty());
    }

    @Test
    public void rootLoggerUsesEmptyName() {
        RecordingSetter setter = new RecordingSetter();
        EnvLogLevelBridge bridge = new EnvLogLevelBridge(setter);

        bridge.apply(List.of(env("", "WARN", false)), true);

        assertEquals(List.of("<root>=WARN"), setter.calls);
    }
}
