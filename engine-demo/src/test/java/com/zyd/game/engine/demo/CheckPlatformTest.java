package com.zyd.game.engine.demo;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link CheckPlatform} 的架构 → classifier 映射。
 *
 * <h2>为什么我单独测这一条</h2>
 * 自检工具的价值全在"它能告诉你该换成哪个 classifier"。如果这个映射错了，
 * 工具会给出<b>看起来正确、实际错误</b>的处置建议 —— 而使用者正是靠它决定要不要改打包配置。
 * <p>
 * 判据取自 Netty 自己的命名（jar 里原生库的文件名）：x86_64 与 aarch_64。
 * 本机是 Windows/amd64，所以这里断言的是"给定架构字符串 → 期望的 classifier"，
 * 与运行平台无关（纯字符串映射）—— 否则这条用例在 CI 的另一种架构上会给出假结论。
 */
public class CheckPlatformTest {

    @Test
    public void x86ArchitecturesMapToLinuxX8664() {
        assertEquals("linux-x86_64", CheckPlatform.classifierFor("amd64"));
        assertEquals("linux-x86_64", CheckPlatform.classifierFor("x86_64"));
        assertEquals("linux-x86_64", CheckPlatform.classifierFor("X64"));
        assertEquals("x86_64", CheckPlatform.expectedNativeSuffix("amd64"));
    }

    /**
     * <b>aarch64 是这一整套检查存在的理由</b>：ARM 服务器 / Apple Silicon 上的 Linux 容器都是 aarch64，
     * 而打包默认固定成 {@code linux-x86_64} —— 那时原生库加载不上、引擎静默退回 NIO。
     * 我把这条单列一个用例，是因为它才是"自检"真正要防的那次事故；x86 那条只是回归。
     */
    @Test
    public void aarch64MapsToLinuxAarch64() {
        assertEquals("linux-aarch_64", CheckPlatform.classifierFor("aarch64"));
        assertEquals("linux-aarch_64", CheckPlatform.classifierFor("arm64"));
        assertEquals("aarch_64", CheckPlatform.expectedNativeSuffix("aarch64"));
    }

    /**
     * 未知架构要原样返回（用于打印"不匹配"），不能抛异常 ——
     * 我要求它保守回显而不是抛，是因为自检工具自己不能成为故障点：
     * 一个"检查环境"的工具在陌生机器上崩掉，等于把"未知"变成了"看起来坏了"。
     */
    @Test
    public void unknownArchitectureIsEchoedInsteadOfThrowing() {
        String suffix = CheckPlatform.expectedNativeSuffix("sparc64");
        assertTrue("未知架构应原样回显，实际：" + suffix, suffix.contains("sparc64"));
        assertEquals("未知架构的处置建议应保守地给 x86_64（最常见的部署目标）",
                "linux-x86_64", CheckPlatform.classifierFor("sparc64"));
    }
}
