package com.zyd.game.engine.session;

import com.zyd.game.engine.api.metrics.EngineMetrics;
import com.zyd.game.engine.config.EngineConfig;
import com.zyd.game.engine.core.ThreadUsageTracker;

/**
 * 会话组件需要的引擎能力（<b>窄视图</b>，backlog 第 15 条的第二个切片，2026-12-07）。
 *
 * <p>
 * <b>它取代了什么</b>：{@link SessionManager}（以及 {@code SessionIdlePolicy}）过去直接持有
 * {@code GameServerEngine}，而它们实际只用到下面四项。持有整个引擎的代价不是内存，是
 * <b>可测性</b>：想验"会话表怎么进怎么出"必须先把配置、事件总线、传输层、扩展扫描全拉起来，
 * 于是这条最热的路径长期只有整体用例（失败时也分不清是会话管理坏了还是引擎没起来）。
 *
 * <p>
 * <b>谁实现它</b>：{@code GameServerEngine} 直接 {@code implements}（它的四个访问器签名本就一致），
 * 因此生产路径<b>没有额外适配对象</b>；测试可以自己给一个假实现。
 *
 * <p>
 * <b>为什么是这四项，而不是再拆细</b>：拆到"只给三个 int 配置值"会让调用方无法在
 * 配置热更新后读到新值（{@code SessionIdlePolicy} 明确要求"配置文件改了阈值下一轮就生效"，
 * 见其类注释），所以配置必须通过 {@link EngineConfig} 现取；其余三项各自是独立能力，
 * 再多拆一层只会把同一个类拆成多个 getter。
 *
 * <p>
 * 并发约定：实现方的这四个方法必须是线程安全的（{@code GameServerEngine} 上它们都是
 * 构造期赋值之后只读）。本接口自身无状态。
 */
public interface SessionRuntimeView {

    /** 运行时配置（只读取值；配置对象本身由引擎在 {@code CONFIG} 阶段填好）。 */
    EngineConfig getConfig();

    /** 线程记账表：新建线程的组件按名字登记，启动日志据此打印"谁用了几个线程"。 */
    ThreadUsageTracker getThreadTrack();

    /** 事件总线提供者：会话关闭 / 空闲事件从这里发布。 */
    EventBusProvider getEventBusProvider();

    /** 指标出口（未注册实现时是 {@code EngineMetrics.NOOP}）。 */
    EngineMetrics metrics();
}
