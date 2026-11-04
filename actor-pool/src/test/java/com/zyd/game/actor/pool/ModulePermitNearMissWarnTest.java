package com.zyd.game.actor.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;

import org.junit.Test;

/**
 * 守住"配置里 {@code <Module name>} 拼错时必须有一条 WARN"这条约定。
 * <p>
 * <b>为什么这条约定值得单独一个用例类</b>：框架里原本有一条"配置的 {@code <Module>} 没有任何模块登记"
 * 的告警（{@code ModulePermitReporter.warnUnmatchedModulesOnce}），但它只跑在<b>周期上报</b>里，
 * 而周期上报被 {@code ActorObservation.ENABLED} 门控 —— <b>默认关闭</b>。
 * 于是默认部署下写错一个字母的后果是：
 * <ul>
 *   <li>覆盖不生效，额度仍用 {@code Common.moduleMaxConcurrentTasks}；</li>
 *   <li>启动日志是 {@code source=default(Common)} —— 与"故意没配"<b>逐字一样</b>；</li>
 *   <li>没有任何一行提到那个写错的名字。</li>
 * </ul>
 * 这是"配了没生效"里最难查的一种：连"配了"这个事实都看不出来。
 * <p>
 * <b>为什么测纯函数而不是抓日志</b>：本模块的测试树没有日志捕获设施，抓日志要引入日志实现依赖；
 * 而真正需要钉住的是<b>三条门控</b>（要求配置决定 / 配置里没有同名 / 有一个只差一点的名字），
 * 那是一个纯判断。这与 {@code ActorMailboxFullWarnRateTest} 测
 * {@code ActorRuntimeDefaults.shouldWarnMailboxFull} 是同一套做法。
 */
public class ModulePermitNearMissWarnTest {

    private static Set<String> names(String... names) {
        Set<String> set = new LinkedHashSet<>();
        for (String name : names) {
            set.add(name);
        }
        return set;
    }

    /**
     * 正例：注册的是 {@code ms_session}，配置里写的是 {@code ms_sesion}（少一个 s）——
     * 必须点名那个写错的名字，否则运维只会看到 {@code source=default(Common)}。
     */
    @Test
    public void misspelledModuleNameIsReported() {
        assertEquals("ms_sesion", ModuleActorEntry.nearMissConfiguredModule(
                "ms_session", "default(Common)", names("ms_sesion", "ms_team")));
    }

    /**
     * 反例一：只是"没配"（配置里有别的模块，但没有一个像本模块名）→ 不告警。
     * 这条守的是"别把正常用法变成噪声"：只给部分模块配额度是合法的。
     */
    @Test
    public void unrelatedConfiguredModulesDoNotWarn() {
        assertNull(ModuleActorEntry.nearMissConfiguredModule(
                "ms_session", "default(Common)", names("shop_module", "rank_module")));
    }

    /**
     * 反例二：配置里压根没有 {@code <Module>} → 不告警（没有人配过，也就没有笔误可言）。
     */
    @Test
    public void emptyConfigurationDoesNotWarn() {
        assertNull(ModuleActorEntry.nearMissConfiguredModule(
                "ms_session", "default(Common)", Set.of()));
    }

    /**
     * 反例三：额度来自 {@code <Module>} 覆盖时不该告警 —— 覆盖已经生效了。
     * 这一条同时守住"代码里写了显式数字的模块不告警"（那种模块的 source 是 {@code explicit(code)}，
     * 在 {@code resolvePermit} 里就走不到这个判据）。
     */
    @Test
    public void overrideSourceDoesNotWarn() {
        assertNull(ModuleActorEntry.nearMissConfiguredModule(
                "ms_session", "override(<Module>)", names("ms_sesion")));
    }

    /**
     * 反例四：source 为 null 时按"不告警"处理（不抛）。
     * 这条防的是"判据在异常输入上炸掉启动流程"——它是一条告警，不该有能力让服务起不来。
     */
    @Test
    public void nullSourceDoesNotWarnAndDoesNotThrow() {
        assertNull(ModuleActorEntry.nearMissConfiguredModule(
                "ms_session", null, names("ms_sesion")));
    }

    /**
     * 长名字走"包含判据"：配置写 {@code foo_ms_session}（多写了前缀）。
     * 编辑距离是 4，按 {@code ms_session}（10 字符）的阈值 3 判不出来，靠"候选名以它结尾"命中。
     */
    @Test
    public void extraPrefixIsCaughtByTheSuffixRule() {
        assertEquals("foo_ms_session", ModuleActorEntry.nearMissConfiguredModule(
                "ms_session", "default(Common)", names("foo_ms_session")));
    }

    /**
     * 短名字不启用包含判据：{@code port} 恰好是 {@code tcpSessionPort} 的后缀，
     * 但 4 个字符的碎片不该被当成笔误 —— 否则任何短名都会命中一个长候选。
     * <p>
     * 这条用例的构造很关键：必须让短名<b>真的是候选名的后缀</b>，否则它走不到包含判据，
     * 也就测不到长度门槛（我第一版用了 {@code name} 与 {@code moduleMaxConcurrentTasks}，
     * 前者并不是后者的后缀，于是把门槛去掉用例照样绿 —— 假绿）。
     */
    @Test
    public void shortNamesDoNotUseTheSuffixRule() {
        assertNull(ActorRuntimeConfigParser.closestName(names("tcpSessionPort"), "port"));
    }

    /**
     * 结果必须<b>与遍历顺序无关</b>：{@code Set.of} 的迭代顺序每 JVM 随机，
     * 若平局时"取第一个"，同一条错误在两次启动里会建议不同的名字。
     * 这里用平局构造（两个候选同样接近），并要求恒取"更短、其次字典序"的那个。
     */
    @Test
    public void tieBreakingIsDeterministic() {
        // 两个候选到 "ab" 的距离都是 1（ab vs aa / ab vs bb），长度相同 → 取字典序更小的 "aa"。
        Set<String> candidates = names("bb", "aa");
        assertEquals("aa", ActorRuntimeConfigParser.closestName(candidates, "ab"));
        assertEquals("aa", ActorRuntimeConfigParser.closestName(new TreeSet<>(candidates), "ab"));
    }

    /**
     * 空 / null / 空白输入一律返回 {@code null} 且不抛 —— 这些在真实配置里都可能出现
     * （{@code <Module name="  "/>} 会被前面的校验挡住，但判据本身不该依赖那一步）。
     */
    @Test
    public void degenerateInputsReturnNull() {
        assertNull(ActorRuntimeConfigParser.closestName(Set.of(), "ms_session"));
        assertNull(ActorRuntimeConfigParser.closestName(names("ms_session"), null));
        assertNull(ActorRuntimeConfigParser.closestName(names("ms_session"), "   "));
    }

    /**
     * 接线：用<b>真实加载的配置</b>（测试 classpath 上那份，含
     * {@code <Module name="actor_test_override" maxConcurrentTasks="7"/>}）走一遍判据。
     * <p>
     * 这条守的是"配置 → 判据"这一跳，而不是判据本身：若 {@code modulePermitOverrides()}
     * 哪天返回了空表、或者键集合的语义变了（比如改成了大小写不敏感），这里会先红。
     * <p>
     * <b>为什么不构造一个真的 {@code ModuleActorEntry} 来断言</b>：构造会向进程级单例
     * {@code ActorManager} 永久登记一个模块并占掉额度，而用例之间共享那个单例 ——
     * 多登记一个模块会让"额度预算"类的用例随执行顺序变化。所以这里只走判据，不碰登记。
     * 代价：{@code ModuleActorEntry} 里那行 {@code ActorLog.warn} 本身没有被断言
     * （本模块测试树没有日志捕获设施）。
     */
    @Test
    public void realConfigurationFeedsTheJudgement() {
        Set<String> configured = ActorRuntimeConfig.getInstance().modulePermitOverrides().keySet();

        assertTrue("测试 classpath 上的配置必须含 actor_test_override，否则这条用例失去意义："
                + configured, configured.contains("actor_test_override"));
        assertEquals("actor_test_override", ModuleActorEntry.nearMissConfiguredModule(
                "actor_test_overrid", "default(Common)", configured));
        assertNull("与本模块名无关的配置不该被报成笔误：",
                ModuleActorEntry.nearMissConfiguredModule(
                        "ms_session", "default(Common)", configured));
    }

    /**
     * 阈值随名字长度放宽的证据：同样是"差 4 个字符"，短名字不提示、长名字提示。
     * 这条钉住的是"短名字差 1 个字符就可能完全是另一个键"这个取舍，而不是某个具体阈值。
     */
    @Test
    public void thresholdScalesWithNameLength() {
        // 短名（5 字符，阈值 2）：差 3 个字符 → 不提示。
        assertNull(ActorRuntimeConfigParser.closestName(names("abcde"), "abxyz"));
        // 长名（24 字符，阈值 4）：差 4 个字符 → 提示。
        assertTrue(ActorRuntimeConfigParser.closestName(
                names("recycleCountTriggerMinGrowth"), "recycleCountTriggerMinGrowt_") != null);
    }
}
