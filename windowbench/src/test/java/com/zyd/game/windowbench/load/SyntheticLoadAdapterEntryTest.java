package com.zyd.game.windowbench.load;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;

import org.junit.Test;

/**
 * 内置模拟负载必须能作为 {@code --adapterClass} 的<b>目标</b>被加载。
 *
 * <h2>为什么需要它</h2>
 * 本副本删掉原版的业务适配器（{@code loads/Sworn*ActorLoad}）之后，{@code --adapterClass}
 * 一度<b>没有任何可用的目标</b>：适配器加载器要求"public 无参构造 + 实现 {@link LoadSource}"，
 * 而 {@link SyntheticLoad} 的构造器当时要求传 {@link com.zyd.game.windowbench.BenchPlan}。
 * 于是文档里的 {@code --adapterClass} 用法实际跑不起来。
 * <p>
 * 现在计划由 SPI 的 {@code prepare(plan)} 注入，本类即可被点名。这条用例守住三件事，
 * 少任何一件都会让"文档里能跑"重新变成"跑不起来"：
 * <ul>
 *   <li>无参构造确实是 {@code public} 的（反射判定，不看注释）；</li>
 *   <li>走<b>真实的加载器</b>（{@link AdapterLoader}）能把它实例化出来 —— 这才是
 *       {@code --adapterClass} 实际走的那条路；</li>
 *   <li>忘了先 {@code prepare} 就 {@code submit} 会<b>明确报错</b>，而不是 NPE 或者静默丢数据。</li>
 * </ul>
 */
public class SyntheticLoadAdapterEntryTest {

    /** {@code --adapterClass} 要写的那串类名（本模块自己的包名 + 类名）。 */
    private static final String ADAPTER_CLASS = "com.zyd.game.windowbench.load.SyntheticLoad";

    @Test
    public void hasPublicNoArgConstructor() throws Exception {
        Constructor<SyntheticLoad> ctor = SyntheticLoad.class.getDeclaredConstructor();
        assertTrue("无参构造必须是 public，否则适配器加载器实例化不了它",
                Modifier.isPublic(ctor.getModifiers()));
    }

    @Test
    public void adapterLoaderCanInstantiateIt() {
        LoadSource load = AdapterLoader.load(ADAPTER_CLASS, null, getClass().getClassLoader());

        assertNotNull("加载器必须能把它实例化出来", load);
        assertTrue("加载出来的应当是 SyntheticLoad（而不是别的实现）", load instanceof SyntheticLoad);
        assertTrue("内置模拟负载的消息体由它自己执行（ownsBody=true），"
                + "所以报告里能分开给出服务时长与排队等待", load.ownsBody());
    }

    @Test
    public void submitBeforePrepareFailsWithVisibleMessage() {
        SyntheticLoad load = new SyntheticLoad();
        try {
            load.submit(0, 1L);
            fail("prepare 之前 submit 必须报错（否则会以 NPE 或静默丢数据的形式出现）");
        } catch (IllegalStateException expected) {
            assertTrue("错误信息应说明要先 prepare：" + expected.getMessage(),
                    expected.getMessage().contains("prepare"));
        }
    }
}
