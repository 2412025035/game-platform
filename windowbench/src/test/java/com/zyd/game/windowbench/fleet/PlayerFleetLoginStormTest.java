package com.zyd.game.windowbench.fleet;

import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.client.ProtoFixtures;
import com.zyd.game.windowbench.client.StubGameServer;
import com.zyd.game.windowbench.fleet.script.BuiltinScripts;
import org.junit.BeforeClass;
import org.junit.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 登录风暴这一族的回归：登录失败计数、登录在途上限、账号池。
 *
 * <h2>为什么这三条放在一起</h2>
 * 它们是同一个故障现场（100 玩家档被登录风暴打断）的三块拼图，破了任意一块，
 * 报告上都会显示成"服务端扛不住"，但真正的原因分别是：
 * 计数被记重（数字虚高一倍）、在途登录数没有闸门（服务端登录限流打满）、
 * 账号反复新建或重号（服务端新手初始化风暴 / 自我顶号）。
 * 三条都<b>可以被证伪</b>：断言写的是具体数字，不是"没抛异常"。
 */
public class PlayerFleetLoginStormTest {

    static {
        // 注册表在 fleet、脚本实现住在 fleet.script —— 装脚本这一步是显式的，
        // 用例在调 FleetConfig.load* / Scripts.* 之前必须先装（见 BuiltinScripts）。
        BuiltinScripts.install();
    }

    private static PbCodec codec;

    @BeforeClass
    public static void loadProto() {
        ProtoFixtures.assumeProtoAssetsAvailable();
        codec = PbCodec.load();
    }

    /**
     * 替身服务器的登录应答：{@code resultConst} 由调用方给，用来造"被拒"与"成功"两种形状。
     */
    private static ProtobufMessage loginResponse(String cmd, int resultConst) {
        ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
        response.putInt("resultConst", resultConst);
        response.putString("resultMsg", resultConst == 1 ? "success" : "被抢先登录，请重试");
        if (resultConst == 1) {
            response.putLong("rqstMsgSeed", 7L);
            response.putLong("userId", 100002L);
        }
        return response;
    }

    /**
     * 登录被服务端拒绝时，"登录失败"只能记<b>一次</b>。
     * <p>
     * 破了它会怎样（实测踩过）：{@code VirtualPlayer.login()} 在抛异常前记一次、
     * {@code PlayerFleet.openPlayer} 捕获后再记一次，同一次拒绝被算成两次失败 ——
     * 报告上"登录失败 106"其实是 53 次拒绝，读的人会以为退化程度比实际严重一倍，
     * 进而把"前提问题"误判成"服务端承载到顶"。
     * <p>
     * 判据就一条：拒绝 N 个玩家，{@code loginsFailed} 必须正好是 N。
     */
    @Test(timeout = 120_000L)
    public void loginRejectionIsCountedOnce() throws Exception {
        int players = 4;
        try (StubGameServer server = new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH,
                (cmd, request) -> PbCodec.CMD_TEST_LOGIN.equals(cmd) ? loginResponse(cmd, 2) : null)) {
            FleetConfig config = FleetConfig.loadDefault()
                    .withPlayers(players)
                    .withScript("idle")
                    .withDuration(Duration.ofSeconds(2))
                    .withLoginStaggerMs(0)
                    .withReconnect(false)
                    .withAccountPrefix("reject-test")
                    .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);

            FleetRun run;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                run = fleet.run("rej");
            }

            assertEquals("N 个玩家被拒就是 N 次失败，不能是 2N", players, run.metrics().loginsFailed());
            assertEquals("被拒的登录不该算成功", 0L, run.metrics().loginsOk());
            assertTrue("失败原因里要能看到返回码: " + run.metrics().failureSamples(),
                    run.metrics().failureSamples().stream().anyMatch(s -> s.contains("resultConst=2")));
        }
    }

    /**
     * {@code maxConcurrentLogins} 必须真的限制<b>在途登录数</b>，而不是只写在配置里。
     * <p>
     * 这是登录风暴的真正闸门：{@code loginStaggerMs} 只管起点间隔，而单次登录要 1~2 秒，
     * 所以 100ms 错峰跑 100 个玩家仍有约 20 个登录在途（服务端登录限流直接打满，
     * 回 {@code 2056 登录繁忙}）。
     * <p>
     * 断言写成<b>正好等于 1</b> 而不是 {@code <= 1}：替身服务器有 2 个工作线程，
     * 上限失效时它能同时处理 2 个登录，观测到的峰值会是 2 —— 这条用例因此是可证伪的。
     * <p>
     * 替身服务器在登录应答里 sleep 30ms，好让并发真的被观测到；不 sleep 的话
     * 几个登录几乎不重叠，上限有没有起作用看不出来。
     */
    @Test(timeout = 120_000L)
    public void loginConcurrencyIsActuallyCapped() throws Exception {
        int players = 8;
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        try (StubGameServer server = new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH,
                (cmd, request) -> {
                    if (!PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                        return null;
                    }
                    int now = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(now, Math::max);
                    try {
                        Thread.sleep(30L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        inFlight.decrementAndGet();
                    }
                    return loginResponse(cmd, 1);
                })) {
            FleetConfig config = FleetConfig.loadDefault()
                    .withPlayers(players)
                    .withScript("idle")
                    .withDuration(Duration.ofSeconds(2))
                    .withLoginStaggerMs(0)          // 刻意不靠错峰：只看在途上限这道闸
                    .withMaxConcurrentLogins(1)
                    .withAccountPrefix("cap-test")
                    .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);

            FleetRun run;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                run = fleet.run("cap");
            }

            assertEquals("全部玩家都应登录成功", players, run.metrics().loginsOk());
            assertEquals("上限 1 时，在途登录数必须正好是 1（上限失效时桩服务器能同时处理 2 个）",
                    1, maxInFlight.get());
        }
    }
}
