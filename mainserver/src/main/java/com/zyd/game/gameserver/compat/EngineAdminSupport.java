package com.zyd.game.gameserver.compat;

import java.util.Objects;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.message.admin.AdminResponse;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.transport.TransportManager;

/**
 * {@link AdminSupport} 的<b>自有引擎</b>实现：回包走 {@code AdminResponse} + {@code ServerContext#sendResponse}，
 * 会话计数走 {@code TransportManager}，其余项按「取不到就明说」处理。
 *
 * <h2>为什么回包不是 {@code sendCmdPbResponse}</h2>
 * 管理应答的帧里没有 cmd 前缀（载荷是 {@code [4 字节结果码][4 字节前缀描述]}），
 * 与扩展 PB 响应不是同一种帧。用 {@code sendCmdPbResponse} 会去查「cmd → 下行消息类名」，
 * 管理通道根本没有那张表。
 *
 * <h2>四项计数的来源与取舍（2026-10-30 逐项核对）</h2>
 * <ul>
 *   <li>{@code registeredSessionCount} / {@code closeSessionCount}：{@code TransportManager} 有现成方法，
 *       语义与外部侧同名方法一致（前者=当前注册会话数，后者=待关闭积压，<b>不是</b>「已关闭数」）。
 *       这两个值经函数式依赖注入，用例可以断言「原样透传」而不必拉起传输层。</li>
 *   <li>{@code newSessionCount}：自有引擎<b>没有</b>这个计数；外部那份是硬编码 {@code return 0}
 *       （反编译核对）。返回 {@code -1} 表示「没这项统计」。</li>
 *   <li>{@code usedDirectMemory} / {@code maxDirectMemory}：外部侧返回的是
 *       {@code PlatformDependent.usedDirectMemory()/maxDirectMemory()}（反编译核对），
 *       也就是 <b>JVM 级</b>的 Netty 直接内存用量，不是引擎状态。自有引擎没有访问器，
 *       而业务侧直接 import {@code io.netty.util.internal.PlatformDependent} 会引入一个
 *       <b>未在 pom 里声明的直接依赖</b>（现在只靠传递依赖），所以这里也返回 {@code -1}。
 *       补齐方式是给 {@code TransportManager} 加一个访问器（属引擎模块，另一会话的范围），
 *       加好之后本类改两行即可。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态（只持上下文与传输管理器引用），线程安全由它们保证。
 */
public final class EngineAdminSupport implements AdminSupport {

    /** 「没有这项统计」的统一返回值。 */
    static final int UNAVAILABLE_COUNT = -1;

    /** 「没有这项统计」的统一返回值（字符串形态）。 */
    static final String UNAVAILABLE_TEXT = "n/a";

    private final ServerContext server;

    /** 已注册会话数 / 待关闭会话数。抽成函数式依赖是为了让用例能断言「原样透传」而不必造传输层。 */
    private final java.util.function.IntSupplier registeredSessionCount;

    private final java.util.function.IntSupplier closeSessionCount;

    private EngineAdminSupport(ServerContext server,
            java.util.function.IntSupplier registeredSessionCount,
            java.util.function.IntSupplier closeSessionCount) {
        this.server = Objects.requireNonNull(server, "server");
        this.registeredSessionCount = Objects.requireNonNull(registeredSessionCount, "registeredSessionCount");
        this.closeSessionCount = Objects.requireNonNull(closeSessionCount, "closeSessionCount");
    }

    /**
     * 生产入口：绑到引擎上下文与传输管理器（组合根在自有引擎启动后调）。
     *
     * <p>为什么计数走两个 {@code IntSupplier} 而不是直接持 {@code TransportManager}：
     * {@code TransportManager} 是<b>类</b>不是接口，构造它要拉起传输与 actor（同 JVM 只能起一次），
     * 用例既造不出来也代理不了。抽成函数式依赖后，用例能用 lambda 断言「值原样透传」。
     */
    public static EngineAdminSupport of(ServerContext server, TransportManager transportManager) {
        Objects.requireNonNull(transportManager, "transportManager");
        return new EngineAdminSupport(server,
                transportManager::getRegisteredSessionCount,
                transportManager::getCloseSessionCount);
    }

    /** 用例入口：自己给两个计数。 */
    public static EngineAdminSupport of(ServerContext server,
            java.util.function.IntSupplier registeredSessionCount,
            java.util.function.IntSupplier closeSessionCount) {
        return new EngineAdminSupport(server, registeredSessionCount, closeSessionCount);
    }

    @Override
    public void sendResponse(int resultCode, String description, Session target) {
        AdminResponse response = new AdminResponse()
                .setResultCode(resultCode)
                .setResultDescription(description);
        server.sendResponse(response, target);
    }

    @Override
    public int newSessionCount() {
        return UNAVAILABLE_COUNT;
    }

    @Override
    public int registeredSessionCount() {
        return registeredSessionCount.getAsInt();
    }

    @Override
    public int closeSessionCount() {
        return closeSessionCount.getAsInt();
    }

    @Override
    public long usedDirectMemory() {
        return UNAVAILABLE_COUNT;
    }

    @Override
    public long maxDirectMemory() {
        return UNAVAILABLE_COUNT;
    }

    @Override
    public String jobWorkersLoad() {
        // 外部侧读的是 userjob 的 worker 负载；自有引擎的任务由会话 lane 承担，
        // 没有「worker 池」这个概念，所以这里没有等价读数（不是漏改）。
        return UNAVAILABLE_TEXT;
    }

    /**
     * 自有引擎没有运行时调整能力：worker（= 请求处理并发）在引擎里是<b>启动期配置</b>
     * （{@code handler.yaml} 的请求处理并发那组键），没有运行期接口。
     *
     * <p>返回 {@link WorkerAdjustOutcome#UNSUPPORTED} 而不是 {@code FAILED}：后者会让运维去查
     * 「worker 池为什么拒绝」，而真相是<b>这项能力不存在</b>。给引擎加运行期调整接口属于
     * 「新增 API」，与能力归属表「必须新增的 engine-api 成员 = 0」的结论冲突，需要单独拍板
     * （见 {@code archive/module-docs/mainserver/userjob-to-lane.md} 第五节）。
     */
    @Override
    public WorkerAdjustOutcome adjustRequestWorkerCount(int size) {
        return WorkerAdjustOutcome.UNSUPPORTED;
    }
}
