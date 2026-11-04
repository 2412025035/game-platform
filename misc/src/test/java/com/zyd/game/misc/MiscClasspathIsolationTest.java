package com.zyd.game.misc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 任务书 §8.2 的验收：<b>查询夹具的 classpath 不含 mainserver、旧引擎与旧公共库也能运行</b>，
 * 且不启动监听端口、不初始化用户、不要求游戏服资源库凭据。
 *
 * <p><b>为什么用「类找不到」来断言 classpath</b>：这是唯一能在用例里直接验证「依赖真的没有」
 * 的办法。读 pom 只能证明「我们没声明」，证明不了「没有从别处传递进来」——
 * 而传递进来的依赖正是这类模块腐化的主要途径（一个 {@code provided} 就够）。
 *
 * <p><b>它守的是什么退化</b>：有人为了「省事」在本模块里 import 一个引擎类型
 * （典型是复用某个 Zone 枚举或某个工具类），misc 从此把整条引擎栈带进 GM 查询进程，
 * 而 §8.2 的「GM 不要求游戏服资源库凭据」也随之失效。本用例会在那一步直接红。
 */
public class MiscClasspathIsolationTest {

    private static final String[] FORBIDDEN = {
            "com.zyd.game.gameserver.ServerLauncher",
            "com.zyd.game.engine.EngineServer",
            "io.netty.channel.Channel",
            "org.apache.logging.log4j.Logger",
            "com.google.protobuf.Message",
            "org.apache.kafka.clients.producer.KafkaProducer",
            "redis.clients.jedis.Jedis",
            "com.mysql.cj.jdbc.Driver",
    };

    @Test
    public void forbiddenRuntimeTypesMustNotBeOnTheClasspath() {
        ClassLoader loader = MiscClasspathIsolationTest.class.getClassLoader();
        for (String name : FORBIDDEN) {
            try {
                Class.forName(name, false, loader);
                fail("misc 的运行期 classpath 上出现了 " + name
                        + "：本模块只允许 JDK（见 module-info 的说明），出现它意味着依赖从别处传进来了");
            } catch (ClassNotFoundException expected) {
                // 预期：这正是「没有那条依赖」的证据
            }
        }
    }

    @Test
    public void previewAndQueryShouldNotStartAnyNonDaemonThread() {
        int before = countNonDaemonThreads();
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, 0L,
                Fixtures.zone(1, 0L, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, 0L, ZoneStatus.OPEN, 2));
        WarZoneRule rule = Fixtures.explicit("ranking", "p", 1L, List.of(List.of(1), List.of(2)));
        PartitionPlan plan = WarZonePartitionCalculator.plan(rule, directory, 0L);
        assertEquals(2, plan.groups().size());
        int after = countNonDaemonThreads();
        assertTrue("纯计算不能创建非守护线程（那就是「偷偷起了个调度器/连接池」），before=" + before
                + " after=" + after, after <= before);
    }

    private static int countNonDaemonThreads() {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && !thread.isDaemon()) {
                count++;
            }
        }
        return count;
    }
}
