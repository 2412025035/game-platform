/**
 * 场景编排：把多个窗口按顺序跑完，并把结果汇总成<b>一份</b>可复盘的报告。
 *
 * <h2>定位</h2>
 * <p>
 * {@link com.zyd.game.windowbench.scenario.Scenario} 是场景模型与 XML 解析，
 * {@link com.zyd.game.windowbench.scenario.ScenarioRunner} 按顺序执行、做断言、汇总留底。
 * 与单次命令模式的差别：多步顺序执行、支持阶段标记与停项、所有步骤的结果汇总进<b>同一个</b>
 * 留底目录（{@code meta / report / steps.tsv / assertions.txt / conclusion.txt}），
 * 一次评估一份归档，而不是散成十几个目录。
 *
 * <h2>边界：断言失败不中断</h2>
 * <p>
 * 断言失败默认<b>不会</b>立即中断（除非配置 {@code onFail=abort}）：一次跑完才能看出
 * 「只是某一步劣化」还是「全程都劣化」。失败通过退出码反映（有断言失败时非 0），
 * 便于接进流水线做门禁；退出码语义见 {@code cli} 包的说明。
 *
 * <h2>安全与并发</h2>
 * <p>
 * 场景文件虽然是「自己人写的」，仍按不可信输入处理：解析统一走 {@code SecureXml}，
 * <b>禁用 DOCTYPE</b>，从根上关掉 XXE 与外部实体展开。
 * <p>
 * 执行是<b>串行</b>的（一个步骤跑完再跑下一个），不持有线程；步骤内部的并发由
 * {@code BenchExecutor} fork 子进程、或由 {@code fleet} 的虚拟玩家负责。
 * 因此本包没有需要同步的状态，也不要在这里加缓存 —— 串行执行下缓存只会掩盖「某步真的没跑」。
 */
package com.zyd.game.windowbench.scenario;
