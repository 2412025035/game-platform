package com.zyd.game.gameserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * 自有引擎生命周期适配器 {@code EngineServerObserver} 的<b>钩子映射</b>：
 * 启动钩子调一次 {@code init}、关闭钩子调一次 {@code destroy}，顺序是 init → destroy。
 *
 * <h2>为什么这条要单独测</h2>
 * 最容易出错的不是「引擎 API 怎么调」，而是<b>钩子对应关系</b>：写错的表现不是编译失败，
 * 而是「基础设施没初始化」—— 那会在第一次登录时以 {@code IllegalStateException} 或 NPE 出现，
 * 报错点离钩子很远。
 *
 * <h2>为什么用替身而不是真跑</h2>
 * 真的 {@code init()} 要连库、连 Redis。这里要验证的是<b>映射</b>（谁调谁、调几次、什么顺序），
 * 不是基础设施本身能不能起来 —— 后者由端到端探针（{@code ServerLauncherProbe}）覆盖。
 *
 * <h2>它证明什么、不证明什么</h2>
 * 证明：适配器只在对应钩子上调用一次 {@code init} / {@code destroy}，且 destroy 在 init 之后。
 * <b>不证明</b>：{@link InfrastructureBootstrap} 里的步骤顺序本身正确（那由端到端探针证明）。
 */
public class EngineLifecycleBridgeTest {

    /** 记录调用的替身：不碰任何外部依赖。 */
    private static final class RecordingBootstrap extends InfrastructureBootstrap {
        private final List<String> calls = new ArrayList<String>();

        @Override
        public void init() {
            calls.add("init");
        }

        @Override
        public void destroy() {
            calls.add("destroy");
        }
    }

    @Test
    public void engineObserverMapsHooksToBootstrap() {
        RecordingBootstrap bootstrap = new RecordingBootstrap();
        EngineServerObserver observer = new EngineServerObserver(bootstrap);

        observer.onServerInit();
        observer.onServerDestroy();

        assertEquals("自有引擎的适配器必须正好调用一次 init、一次 destroy", 2, bootstrap.calls.size());
        assertEquals("init", bootstrap.calls.get(0));
        assertEquals("destroy", bootstrap.calls.get(1));
    }

    /**
     * 无参构造必须可用：{@code observer.yaml} 按类名反射创建观察者 ——
     * 少了无参构造，启动期就会炸（而报错点离配置很远）。
     */
    @Test
    public void engineObserverHasNoArgConstructor() throws Exception {
        assertTrue("EngineServerObserver 必须有 public 无参构造（observer.yaml 里写的是类名）",
                EngineServerObserver.class.getConstructor() != null);
    }
}
