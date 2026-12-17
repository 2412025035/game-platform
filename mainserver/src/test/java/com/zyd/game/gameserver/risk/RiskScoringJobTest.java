package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.After;
import org.junit.Test;
import com.zyd.game.risk.RiskFactAggregator;
import com.zyd.game.risk.RiskFacts;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskScoringRules;
import com.zyd.game.risk.RiskSignalResult;
import com.zyd.game.risk.RiskSnapshot;
import com.zyd.game.risk.RiskWhitelist;

/** 评分任务与本地档位叠加：只发布有风险者、与远端取较高者、不降级服务下发的档位。 */
public class RiskScoringJobTest {

    @After
    public void tearDown() {
        RiskRuntime.reset();
    }

    private static RiskFacts bot(long userId) {
        return new RiskFacts(userId, 60, 0, 0, 25, 1000);
    }

    private static RiskFacts human(long userId) {
        return new RiskFacts(userId, 100, 0, 0, 1, 800);
    }

    @Test
    public void publishesOnlyFlaggedPlayers() {
        RiskFactAggregator aggregator = new RiskFactAggregator(60_000, 100);
        RiskScoringJob job = new RiskScoringJob(aggregator, RiskScoringRules.defaults());
        // 直接喂事实：bot 恒定间隔，human 不规律。
        for (int i = 0; i < 26; i++) {
            aggregator.onFact(1L, "march", 1000, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        }
        for (int i = 0; i < 5; i++) {
            aggregator.onFact(2L, "x", 600 + i * 350, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        }

        job.run();

        Map<Long, RiskLevel> levels = RiskRuntime.localLevels();
        assertTrue("脚本号被降档", levels.containsKey(1L));
        assertTrue("正常玩家不进表", !levels.containsKey(2L));
    }

    @Test
    public void localLevelCannotDowngradeRemoteBan() {
        RiskRuntime.apply(new RiskSnapshot(Map.of(9L, RiskLevel.L6_BAN), java.util.Set.of(),
                RiskWhitelist.EMPTY));
        RiskRuntime.updateLocalLevels(Map.of(9L, RiskLevel.L2_THROTTLE));

        assertEquals("服务下发的封禁不能被本地评分降回去", RiskLevel.L6_BAN, RiskRuntime.levelOf(9L));
    }

    @Test
    public void localLevelRaisesRemoteNormal() {
        RiskRuntime.updateLocalLevels(Map.of(9L, RiskLevel.L2_THROTTLE));
        assertEquals(RiskLevel.L2_THROTTLE, RiskRuntime.levelOf(9L));
        assertEquals("未评分的玩家仍是 L0", RiskLevel.L0_NORMAL, RiskRuntime.levelOf(10L));
    }

    @Test
    public void runReplacesWholeTable() {
        RiskRuntime.updateLocalLevels(Map.of(5L, RiskLevel.L2_THROTTLE));
        RiskFactAggregator aggregator = new RiskFactAggregator(60_000, 100);
        new RiskScoringJob(aggregator, RiskScoringRules.defaults()).run();
        assertTrue("没有事实时整体替换为空表，不留旧档位", RiskRuntime.localLevels().isEmpty());
    }
}
