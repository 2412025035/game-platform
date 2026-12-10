package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorScope;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 归属域索引：{@code scope → actorIds} 与 {@code actorId → scope} 两张表（包内可见）。
 *
 * <h2>职责</h2>
 * <ul>
 *   <li>{@link #register(String, ActorScope)}：在邮箱创建成功后调用；</li>
 *   <li>{@link #unregister(String)}：在邮箱摘除时调用（<b>所有</b>摘除路径）；</li>
 *   <li>{@link #snapshot(ActorScope)}：返回该 scope 下的 actorId 快照；</li>
 *   <li>{@link #markClosing(ActorScope)} / {@link #isClosing(ActorScope)} / {@link #clearClosing(ActorScope)}：
 *       防复活（closing 期间拒绝创建该 scope 的 actor）；</li>
 *   <li>{@link #describe()}：诊断。</li>
 * </ul>
 *
 * <h2>单点维护（改这里之前必读）</h2>
 * {@code register} 只在 {@link ActorRuntime} 的 {@code mailboxMap.computeIfAbsent} 成功分支调用一次；
 * {@code unregister} 只在 {@link ActorMailboxInventory} 的移除方法里调用。
 * <b>任何新增的摘除路径都必须经过 {@link ActorMailboxInventory}</b> ——
 * 否则索引会残留「已不存在的 actor」，之后 {@code closeScope} 会对幽灵 actor 投递 Stop。
 *
 * <h2>并发约定</h2>
 * 两张表都是 {@code ConcurrentHashMap}（{@code byActor} 用 {@code newKeySet()}），
 * <b>不加锁</b>：登记/摘除是幂等写，快照是弱一致读（允许看到登记前/摘除后的状态，
 * 因为 {@code closeScope} 会先 markClosing 再快照，期间不会再有新 actor 进来）。
 */
final class ActorScopeIndex {

    /** scope → 该 scope 下的 actorId 集合。 */
    private final Map<ActorScope, Set<String>> byScope = new ConcurrentHashMap<>();

    /** actorId → 它所属的 scope（一个 actor 最多一个）。 */
    private final Map<String, ActorScope> byActor = new ConcurrentHashMap<>();

    /** 正在关闭的 scope：期间拒绝创建新 actor（防复活）。 */
    private final Set<ActorScope> closing = ConcurrentHashMap.newKeySet();

    /**
     * 登记一个 actor 的归属域。actorId 重复登记同一 scope 是幂等的。
     * <p>
     * 若同一 actorId 先登记到另一个 scope（正常不会发生：scope 在创建时解析一次），
     * 会先从旧 scope 摘除再登记新的，避免索引里出现「一个 actor 两个 scope」。
     */
    void register(String actorId, ActorScope scope) {
        if (actorId == null || scope == null) {
            return;
        }
        ActorScope previous = byActor.put(actorId, scope);
        if (previous != null && !previous.equals(scope)) {
            removeFromScope(previous, actorId);
        }
        byScope.computeIfAbsent(scope, ignored -> ConcurrentHashMap.newKeySet()).add(actorId);
    }

    /**
     * 摘除一个 actor 的归属域。所有邮箱摘除路径都必须调用它（见类注释的单点维护）。
     */
    void unregister(String actorId) {
        if (actorId == null) {
            return;
        }
        ActorScope scope = byActor.remove(actorId);
        if (scope != null) {
            removeFromScope(scope, actorId);
        }
    }

    private void removeFromScope(ActorScope scope, String actorId) {
        // computeIfPresent 只锁这一个键：清空后返回 null 即删除该键，
        // 避免关闭过大量 scope 后 map 留下永久为空的条目。
        byScope.computeIfPresent(scope, (ignored, members) -> {
            members.remove(actorId);
            return members.isEmpty() ? null : members;
        });
    }

    /**
     * 该 scope 下 actorId 的快照。返回新集合，调用方可以安全遍历。
     */
    Set<String> snapshot(ActorScope scope) {
        Set<String> members = scope == null ? null : byScope.get(scope);
        return members == null ? Set.of() : Set.copyOf(members);
    }

    /** 当前有 actor 的 scope 数。 */
    int size() {
        return byScope.size();
    }

    /** 当前登记的 actor 总数。 */
    int actorCount() {
        return byActor.size();
    }

    /** 标记 scope 正在关闭：之后创建该 scope 的 actor 会被拒绝。 */
    void markClosing(ActorScope scope) {
        if (scope != null) {
            closing.add(scope);
        }
    }

    /** 该 scope 是否正在关闭。 */
    boolean isClosing(ActorScope scope) {
        return scope != null && closing.contains(scope);
    }

    /** 清除 closing 标记，允许该 scope 重新创建 actor（切回本机时调用）。 */
    void clearClosing(ActorScope scope) {
        if (scope != null) {
            closing.remove(scope);
        }
    }

    /**
     * 诊断摘要：scope 数、actor 总数、成员最多的 5 个 scope。
     * <p>
     * 只做无锁读；结果弱一致（并发登记/摘除期间可能略有出入），用于观测而不是精确对账。
     */
    String describe() {
        List<Map.Entry<ActorScope, Integer>> sizes = new ArrayList<>(byScope.size());
        for (Map.Entry<ActorScope, Set<String>> entry : byScope.entrySet()) {
            sizes.add(Map.entry(entry.getKey(), entry.getValue().size()));
        }
        sizes.sort(Comparator.<Map.Entry<ActorScope, Integer>>comparingInt(Map.Entry::getValue).reversed());
        List<String> top = new ArrayList<>();
        int limit = Math.min(5, sizes.size());
        for (int i = 0; i < limit; i++) {
            Map.Entry<ActorScope, Integer> entry = sizes.get(i);
            top.add(entry.getKey().kind() + ":" + entry.getKey().id() + "=" + entry.getValue());
        }
        return "scopes=" + byScope.size()
                + ", actors=" + byActor.size()
                + ", closing=" + closing.size()
                + ", top=" + top;
    }

    /** 只读的 scope 集合（诊断用）。 */
    Collection<ActorScope> scopes() {
        return Set.copyOf(byScope.keySet());
    }
}
