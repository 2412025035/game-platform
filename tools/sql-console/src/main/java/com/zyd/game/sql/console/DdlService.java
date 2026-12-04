package com.zyd.game.sql.console;

import java.util.List;

/**
 * <b>「批量改结构」的抽象</b>：给页面提供 scope 列表、执行计划与逐库报告。
 *
 * <h2>为什么要抽象</h2>
 * 真正的实现（{@link OpsDdlService}）依赖 `ops-toolkit` 的 DDL 引擎，连的是资源库与多实例；
 * 用例不能连库，所以路由、JSON 形状这些上层逻辑测的是这个接口的假实现。
 *
 * <h2>语义</h2>
 * <ul>
 *   <li>分片范围（{@code user} / {@code zone} / {@code all}）：连接必须指向<b>资源库</b>，
 *       实例与库名由 {@code DdlTargetDiscovery} 从 {@code LogicDbSource} / {@code PhysicalDbSource}
 *       发现（与 {@code DdlBatchMain} 同一份代码）；</li>
 *   <li>单库范围（{@code resource} / {@code config} / …）：连接直接指向目标实例，库名由 scope 给出；</li>
 *   <li>计划为空 → 抛 {@link IllegalArgumentException}（静默跑 0 个库会被读成「已经建好」）；</li>
 *   <li>失败即停，剩余目标列在 {@link RunView#remaining()}。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现必须允许并发调用（HTTP 层多线程）；单次批量执行本身是串行的。
 */
public interface DdlService {

    /** 一个作用范围（来自 {@code DdlScope}）。 */
    record ScopeInfo(String value, boolean sharded, List<String> databases) {
    }

    /** 一个「实例 + 库」目标（不含口令）。 */
    record Target(String instance, String database) {
    }

    /** 执行计划（预览）。 */
    record PlanView(String scope, boolean sharded, List<Target> targets, int databases, List<String> lines) {
    }

    /** 一次批量执行的结果。{@code failedTarget}/{@code error} 在全部成功时为 {@code null}/{@code ""}。 */
    record RunView(boolean ok, String summary, List<Target> succeeded, Target failedTarget, String error,
                   List<Target> remaining, long elapsedMs, List<String> lines) {
    }

    /** 全部作用范围。 */
    List<ScopeInfo> scopes();

    /**
     * 只做发现，不执行（对应 {@code DdlBatchMain --dry-run}）。
     *
     * @param appScopes 资源库 {@code AppScopes} 过滤，{@code a/b} 或 {@code a,b}；空 = 不过滤
     * @throws IllegalArgumentException scope 不合法 / 计划为空
     * @throws IllegalStateException    扫描实例失败（消息带实例名）
     */
    PlanView plan(ConnectionProfile profile, String scope, String appScopes);

    /**
     * 执行幂等 DDL 脚本。
     *
     * @param sql 脚本（可含多条语句；分片范围里不能有 {@code USE}）
     * @throws IllegalArgumentException scope 不合法 / 脚本为空 / 含 {@code USE} / 计划为空
     * @throws IllegalStateException    扫描实例失败
     */
    RunView run(ConnectionProfile profile, String scope, String appScopes, String sql);
}
