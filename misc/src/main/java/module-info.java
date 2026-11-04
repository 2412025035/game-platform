/**
 * 公共领域层：区服目录、战区规则与已发布快照、查询与发布契约。
 *
 * <h2>在模块图中的位置</h2>
 * <pre>
 *   游戏服组合根 ─┐
 *   跨服组合根 ──┼──→ misc（本模块）
 *   GM 查询/管理 ┘
 * </pre>
 * 依赖方向单向：<b>本模块不认识</b> engine、actor、mainserver、windowbench，
 * 也不认识任何存储或通信构件。存储适配器与通信适配器由各角色的组合根提供，
 * 由组合根去 {@code requires} 本模块，而不是反过来。
 *
 * <h2>为什么这里没有 requires</h2>
 * 一个 {@code requires} 都没有，意味着本模块只用 {@code java.base}。
 * 这是任务书 §8.2 的验收条件之一：查询夹具的 classpath 不含 mainserver、旧引擎与旧公共库
 * 也能运行，且不启动监听端口、不初始化用户、不要求游戏服资源库凭据。
 * 一旦有人往这里加依赖，会先在模块描述符上看到「这里原本是空的」，
 * 而不是在 pom 里悄悄多出一行 —— 那行会被游戏服、跨服、GM 三个角色同时继承。
 *
 * <h2>四个包为什么这样分</h2>
 * <ul>
 *   <li>{@code zone} —— 输入（只读目录：身份、合服映射、开服信息）；</li>
 *   <li>{@code warzone} —— 纯计算与不可变结果（规则、预览、快照、查询）；</li>
 *   <li>{@code warzone.publish} —— 写入侧契约（仓储 + 发布服务 + 结果）。
 *       与 {@code warzone} 分开是因为它的实现者必须做持久化事务，而计算侧必须零依赖 ——
 *       混在一个包里会让「我只想算一下」的调用方看到一堆存储接口；</li>
 *   <li>{@code warzone.sync} —— 只读侧的刷新与预加载（本地缓存 + 就绪判定 + 从来源拉取）。
 *       与 {@code warzone.publish} 分开是因为它<b>没有任何写入 API</b>：
 *       游戏服的组合根只需要引这个包，就不可能在编译期误用发布能力。</li>
 * </ul>
 *
 * @see com.zyd.game.misc.zone
 * @see com.zyd.game.misc.warzone
 * @see com.zyd.game.misc.warzone.publish
 * @see com.zyd.game.misc.warzone.sync
 */
module com.zyd.game.misc {

    exports com.zyd.game.misc.zone;
    exports com.zyd.game.misc.warzone;
    exports com.zyd.game.misc.warzone.publish;
    exports com.zyd.game.misc.warzone.sync;
}
