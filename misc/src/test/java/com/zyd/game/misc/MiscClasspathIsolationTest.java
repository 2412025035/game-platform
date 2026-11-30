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
 * 任务书 §8.2 的验收：<b>查询测试样例的 classpath 不含 mainserver、旧引擎与旧公共库也能运行</b>，
 * 且不启动监听端口、不初始化用户、不要求游戏服资源库凭据。
 *
 * <p><b>为什么用「类找不到」来断言 classpath</b>：这是唯一能在用例里直接验证「依赖真的没有」
 * 的办法。读 pom 只能证明「我们没声明」，证明不了「没有从别处传递进来」——
 * 而传递进来的依赖正是这类模块腐化的主要途径（一个 {@code provided} 就够）。
 *
 * <p><b>它守的是什么退化</b>：有人为了「省事」在本模块里 import 一个引擎类型
 * （典型是复用某个 Zone 枚举或某个工具类），misc 从此把整条引擎栈带进 GM 查询进程，
 * 而 §8.2 的「GM 不要求游戏服资源库凭据」也随之失效。本用例会在那一步直接红。
 *
 * <p><b>数据层的例外（2026-11-19）</b>：misc 现在显式依赖 {@code com.zyd.game.data}
 * （JDBC 薄封装 + 连接池 + Redis 客户端），所以 {@code redis.clients.jedis.Jedis} 与
 * {@code com.zaxxer.hikari.HikariDataSource} 会在 classpath 上 —— 这是有意允许的，
 * 因为 misc 是游戏服 / GM / 跨服 / 战斗服共用的模块，数据访问是它们共同的能力。
 * 仍然<b>不允许</b>的是「引擎 / 传输 / 日志实现 / 协议库 / JDBC 驱动」：
 * 那些会把 GM 查询进程拖成半个游戏服，而它们与数据访问无关。
 *
 * <p><b>配置读取的例外（2026-11-26）</b>：misc 新增了 JSONL 配置读取器，
 * 因此显式依赖自有 {@code com.zyd.game.config.schema}（描述符 / 问题模型）与
 * {@code com.google.gson}（逐行解析 JSONL）。两者都只做内存解析，
 * 不引入传输、线程与连接池，所以上面的隔离结论不受影响。
 */
public class MiscClasspathIsolationTest {

    private static final String[] FORBIDDEN = {
            "com.zyd.game.gameserver.ServerLauncher",
            "com.zyd.game.engine.EngineServer",
            "io.netty.channel.Channel",
            "org.apache.logging.log4j.Logger",
            "com.google.protobuf.Message",
            "org.apache.kafka.clients.producer.KafkaProducer",
            "com.mysql.cj.jdbc.Driver",
    };

    @Test
    public void forbiddenRuntimeTypesMustNotBeOnTheClasspath() {
        ClassLoader loader = MiscClasspathIsolationTest.class.getClassLoader();
        for (String name : FORBIDDEN) {
            try {
                Class.forName(name, false, loader);
                fail("misc 的运行期 classpath 上出现了 " + name
                        + "：本模块只允许 JDK、自有 data-support / config-schema 与 junit、gson"
                        + "（见 module-info 的说明），"
                        + "出现它意味着引擎/传输/协议栈从别处传进来了");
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
