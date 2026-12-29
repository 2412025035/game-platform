package com.zyd.game.actor.pool;

import java.util.function.LongPredicate;

/**
 * 主体（用户）离线回收。我让判据完全由业务给出，框架只负责每次扫描问一次 —— 因为"谁离线了"只有业务知道。
 * <pre>{@code
 * // 入口类：维度控制与判据接线都在这一处
 * @Override
 * protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
 *     return actorKey.id() == SYSTEM_OWNER_ID
 *             ? ActorLifecyclePolicy.ALWAYS_ALIVE                       // 全服对象：常驻
 *             : ActorSubjectOfflinePolicy.of(
 *                     "user-offline-5min",
 *                     actorKey.id(),
 *                     this::isSubjectRecyclable);                        // 留空方法，业务实现
 * }
 *
 * @Override
 * protected boolean isSubjectRecyclable(long subjectId) {
 *     return userService.offlineDuration(subjectId) >= Duration.ofMinutes(5);
 * }
 * }</pre>
 * <h2>为什么判据不放在框架里</h2>
 * "主体是否在线"是业务事实（心跳 / 会话生命周期 / 登录登出时间戳），框架无法从 actorId 推断 ——
 * 曾经试过"框架维护一张按维度注册的在线表 + 离线缓冲计时"，代价是 3 个类型 + 2 个进程级静态状态，
 * 而业务侧零使用（2026-09-24 删除，见 {@code archive/module-docs/actor-virtual/actor-stateful-design.md} §25.7）。
 * 现在框架只保留"问一次"这个动作，<b>连缓冲期都由业务的判据自己表达</b>
 * （例如 {@code offlineDuration(userId) >= 5min}），所以框架不再需要维护计时器。
 * <h2>判据的三条约束（写在这里，因为实现它的人不会去看框架其它文件）</h2>
 * <ol>
 *   <li><b>必须是非阻塞的本地查询</b>：它在<b>共享回收线程</b>上同步执行（控制面定时池只有 2 个线程，
 *       服务所有 runtime），一次查库 / RPC 会拖住所有档位的回收与看门狗；</li>
 *   <li><b>判据是"主体"的，不是"actor 自己"的</b>：用户本身也是一个 actor，
 *       用"actor 是否存活"决定"actor 该不该回收"在要回收用户 actor 时自相矛盾；</li>
 *   <li><b>返回 true 表示"允许回收"，不是"立刻消失"</b>：邮箱忙时不回收，
 *       持状态的 actor 还要先走 passivation（业务落库）—— 见 {@link ActorLifecyclePolicy} 的语义边界。</li>
 * </ol>
 * <p>
 * <b>为什么它自己带 {@code subjectId}</b>：判定接口只有"当前时间 / 最后活动时间"两个入参，
 * 而本策略的判据来自策略自己的知识（该 actor 绑定的主体）—— 所以主体 id 在构造时绑定。
 * 代价是"每个 actor 一个策略实例"（在 {@code mailboxLifecyclePolicyOf} 里创建，一次分配、
 * 之后只读），换来的是框架侧零状态：没有在线表、没有计时器、没有"没注册就回退"的分支。
 *
 * @param name                 策略名（非空白；日志与排查用）
 * @param subjectId            该 actor 绑定的主体 id（{@code actorKey.id()}，用户维度即 userId）
 * @param subjectRecyclableById 主体现在能不能被回收（入参是 {@code subjectId}）；
 *                              必须是非阻塞的本地查询（见上面第 1 条约束）
 */
public record ActorSubjectOfflinePolicy(
        String name,
        long subjectId,
        LongPredicate subjectRecyclableById
) implements ActorLifecyclePolicy {

    public ActorSubjectOfflinePolicy {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        if (subjectRecyclableById == null) {
            throw new IllegalArgumentException("subjectRecyclableById must not be null");
        }
    }

    /**
     * 构造入口。我加 {@code of} 是为了可读性：三参构造在调用点看不出哪个是哪个。
     */
    public static ActorSubjectOfflinePolicy of(
            String name,
            long subjectId,
            LongPredicate subjectRecyclableById
    ) {
        return new ActorSubjectOfflinePolicy(name, subjectId, subjectRecyclableById);
    }

    @Override
    public boolean canRecycle(long nowMillis, long lastActiveMillis) {
         // 我只看主体状态：不看"这个 actor 多久没活动"（在线用户可能长时间沉默），也不看它自己是否存活。
        return subjectRecyclableById.test(subjectId);
    }

    /**
     * 我不读"最后活动时间"：本策略的判据来自业务（主体状态），
     * 所以邮箱连提交热路径上那次原子写都可以省掉。
     */
    @Override
    public boolean needsLastActiveMillis() {
        return false;
    }
}