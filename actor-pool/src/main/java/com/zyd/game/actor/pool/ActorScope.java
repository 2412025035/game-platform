package com.zyd.game.actor.pool;

/**
 * 归属域：一个可以被整体关闭的 actor 集合，形如 {@code (kind, id)}。
 * <p>
 * <b>kind 是字符串而不是枚举</b>：新增归属维度（例如未来的 {@code team} / {@code auction}）
 * 不该改框架。约定取值：
 * <ul>
 *   <li>{@code unit}：合服单元。{@code id} 就是 {@code ZoneUnitId}（原 {@code ZoneUnitId}）；
 *       切主时关闭该单元的全部 actor；</li>
 *   <li>{@code guild}：军团。军团解散时关闭；</li>
 *   <li>{@code user}：用户。登出 / 换进程时关闭。</li>
 * </ul>
 *
 * <h2>约束</h2>
 * <ul>
 *   <li>一个 actor 最多属于一个 scope，创建时由 {@code ActorTypeEntry#scopeOf} 声明，之后不可变；</li>
 *   <li>scope 只在<b>创建时</b>解析一次，之后不再查询（避免业务状态变化导致索引与声明不一致）；</li>
 *   <li>{@code kind} 不能为空、不能含 {@code ':'}（它参与日志定位，含冒号会让分段歧义）。</li>
 * </ul>
 *
 * <h2>与 {@link ActorSubjectOfflinePolicy} 的关系</h2>
 * 后者是「单个主体是否可回收」，本类是「一个归属域下所有 actor 一起关闭」。两者正交：
 * 一个 actor 可以既有空闲回收策略，又属于某个 scope。
 *
 * <h2>并发约定</h2>
 * record 不可变，可安全作为 {@code ConcurrentHashMap} 的键。
 */
public record ActorScope(String kind, long id) {

    /**
     * 校验 kind。空值 / 空白 / 含冒号都会让索引与日志出现歧义，所以在构造期直接失败。
     */
    public ActorScope {
        if (kind == null || kind.isBlank()) {
            throw new IllegalArgumentException("scope kind must not be blank");
        }
        if (kind.indexOf(':') >= 0) {
            throw new IllegalArgumentException("scope kind must not contain ':'");
        }
    }
}
