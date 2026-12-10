package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorLog;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * <b>邮箱清单</b>。我让它只负责"按 actorId / 模块前缀查询与摘除"，并且只给框架自己用。
 * <p>
 * <b>为什么把它从 {@link ActorRuntime} 里拆出来</b>：这些方法共享一个很窄的上下文 ——
 * 只读写"actorId -&gt; 邮箱"这张索引，以及"摘除一个邮箱时该做的收尾"。
 * 它们<b>不碰</b>调度循环、并发窗口许可、回收定时任务、关闭状态机。
 * 把它们和那几件事混在一个 1700 行的类里，是"读一个模块前缀查询要先翻过窗口与调度"的原因。
 * <p>
 * <b>为什么拆出来不破坏封装</b>：本类与 {@link ActorRuntime} 在<b>同一个包</b>里，
 * 因此它仍然是 {@code package-private}，对外部（业务模块）不可见 ——
 * 这正是"包内拆协作者"而不是"拆子包"的理由（拆子包会迫使这些内部类型变 public，
 * 或者形成包级循环依赖，见 {@code actor-virtual} 模块的 {@code copilot-instructions.md} §四）。
 *
 * <h2>依赖方向</h2>
 * 本类单向依赖 {@link ActorMailboxInventoryPort} 提供的三件事，都是"摘除一个邮箱"的收尾动作，
 * 而<b>不是</b>反向依赖整个 runtime：
 * <ul>
 *   <li>{@link ActorMailboxInventoryPort#tryRemoveMailbox}：真正把邮箱从索引摘掉（要过邮箱自己的提交锁）；</li>
 *   <li>{@link ActorMailboxInventoryPort#dispatchActorDestroy}：摘除后异步回调 {@code onDestroy}；</li>
 *   <li>{@link ActorMailboxInventoryPort#mustConsumeInFlight}：判断"必须消费"的消息是否还有在途。</li>
 * </ul>
 * 这三件事都<b>只能由 runtime</b>做（前者要索引，后两者要执行器与计数），
 * 所以用回调而不是让本类自己去碰 runtime 的内部字段 —— 拆完之后
 * "谁拥有索引"仍然只有一个答案。
 *
 * <h2>并发约定</h2>
 * 本类<b>不持有锁</b>，也不引入新的同步：{@link #mailboxMap} 是并发的
 * {@code ConcurrentHashMap}，而"判定 + 摘除"的原子性由邮箱自己的提交锁保证
 * （见 {@link ActorMailboxInventoryPort#tryRemoveMailbox}）。因此本类的方法可以从 dispatcher 线程、
 * 控制面线程或业务线程调用。
 */
public final class ActorMailboxInventory {

    /**
     * actorId → 邮箱的运行态索引。它由 runtime 拥有，我只使用引用、不改归属。
     */
    private final Map<String, ActorMailbox> mailboxMap;
    /**
     * 收尾动作提供者。我把它做成接口，好让清单不必认识整个 runtime。
     */
    private final ActorMailboxInventoryPort host;

    public ActorMailboxInventory(Map<String, ActorMailbox> mailboxMap, ActorMailboxInventoryPort host) {
        this.mailboxMap = mailboxMap;
        this.host = host;
    }

    /**
     * 给"可能持有状态"的邮箱投一次 passivation。我先把已退休的从名单里剔除，免得对已摘除的邮箱投递。
     * <p>
     * 抽成静态方法：调用方（关闭流程与模块卸载）都在<b>反复补投</b>同一份名单，
     * 名单本身是调用方的局部变量，不需要本类持有任何状态。
     */
    public static void requestPassivation(List<ActorMailbox> holders) {
        holders.removeIf(ActorMailbox::isRetired);
        for (ActorMailbox mailbox : holders) {
            // 先做不拿锁的预判：已保存 / 在途的邮箱这一轮不必再问。补投循环每 20ms 跑一轮，
            // 2 万 actor 时逐个个进锁就是每秒百万级加解锁（详见 ActorMailbox#shutdownPassivationSettled）。
            // 预判是"每轮重新算"的，所以新消息入队或 passivation 失败后它仍会被重新问到。
            if (!mailbox.shutdownPassivationSettled()) {
                mailbox.requestShutdownPassivation();
            }
        }
    }

    /**
     * 当前<b>可能持有状态</b>的邮箱。我用它给关服/卸载挑出"需要一次 passivation 机会"的对象。
     * <p>
     * 判定用 {@link ActorMailbox#mayHoldState()} 而不是"已有 actor 实例"：邮箱可能刚建好、
     * 第一条消息还没执行（actor 稍后才创建），漏掉这种邮箱就是丢状态。
     */
    public List<ActorMailbox> stateHolders() {
        List<ActorMailbox> holders = new ArrayList<>();
        for (ActorMailbox mailbox : mailboxMap.values()) {
            if (mailbox.mayHoldState()) {
                holders.add(mailbox);
            }
        }
        return holders;
    }

    /**
     * 当前仍属于该 module 的邮箱数量。我用它做模块重绑校验。
     */
    public int countOfModule(String module) {
        if (module == null || module.isBlank()) {
            return 0;
        }
        return withPrefix(module + ActorKey.SEPARATOR).size();
    }

    /**
     * 该 module 的遗留邮箱样例 actorId。我给几个样例，好让人直接定位而不是只看数量。
     */
    public List<String> sampleIdsOfModule(String module, int limit) {
        if (module == null || module.isBlank()) {
            return List.of();
        }
        List<ActorMailbox> matched = withPrefix(module + ActorKey.SEPARATOR);
        int bound = Math.min(Math.max(1, limit), matched.size());
        List<String> samples = new ArrayList<>(bound);
        for (int i = 0; i < bound; i++) {
            samples.add(matched.get(i).actorId());
        }
        return samples;
    }

    /**
     * 取 actorId 以 {@code prefix} 开头的全部邮箱。我按前缀取，因为模块的 actorId 都以 {@code module:} 开头。
     */
    List<ActorMailbox> withPrefix(String prefix) {
        List<ActorMailbox> matched = new ArrayList<>();
        for (ActorMailbox mailbox : mailboxMap.values()) {
            if (mailbox.actorId().startsWith(prefix)) {
                matched.add(mailbox);
            }
        }
        return matched;
    }

    /**
     * 摘除某个 module 的全部邮箱，返回成功摘除的数量。我让模块卸载走这条（含一次 passivation）。
     * <p>
     * 与关服的区别：只处理该 module 的前缀，且<b>不改变 runtime 的全局状态</b>（runtime 继续服务其它模块）。
     * 与关服的相同点（有意保持一致）：
     * <ol>
     *   <li>先给有状态的邮箱投递一次 passivation（此时该模块已注销绑定，新提交会立刻失败，
     *       因此队列只会变空、不会再增长 —— 这是"卸载能收敛"的前提）；</li>
     *   <li>等待邮箱空闲与 passivation 完成，超时后停止（不无限等）；</li>
     *   <li>摘除时<b>生命周期策略不参与判定</b>，但"状态未保存成功"仍然会拒绝摘除 ——
     *       卸载不能成为丢数据的理由，剩下的邮箱会保留并记警告。</li>
     * </ol>
     *
     * @param module    模块名（actorId 的第一段）
     * @param timeoutMs 等待排空 + passivation 的上限
     * @return 成功摘除的邮箱数量
     */
    public int removeMailboxesOfModule(String module, long timeoutMs) {
        if (module == null || module.isBlank()) {
            return 0;
        }
        return removeTargets(withPrefix(module + ActorKey.SEPARATOR), timeoutMs, "module=" + module);
    }

    /**
     * 摘除指定 actorId 的邮箱（{@code closeScope} 用）。
     * <p>
     * 与 {@link #removeMailboxesOfModule} 的收尾动作完全相同：先投一次 passivation，
     * 再按超时等待空闲并逐个摘除。目标集合来自归属域索引的快照，可能跨多个类型 / lane。
     *
     * @param actorIds  要摘除的 actorId
     * @param timeoutMs 等待排空 + passivation 的上限
     * @return 成功摘除的邮箱数量
     */
    public int removeMailboxesOfIds(java.util.Collection<String> actorIds, long timeoutMs) {
        if (actorIds == null || actorIds.isEmpty()) {
            return 0;
        }
        List<ActorMailbox> targets = new ArrayList<>(actorIds.size());
        for (String actorId : actorIds) {
            ActorMailbox mailbox = actorId == null ? null : mailboxMap.get(actorId);
            if (mailbox != null) {
                targets.add(mailbox);
            }
        }
        return removeTargets(targets, timeoutMs, "actorIds=" + actorIds.size());
    }

    /**
     * 摘除一组邮箱的共用实现：passivation → 等空闲 → 摘除，超时后停止。
     * <p>
     * 与关服的区别：<b>不改变 runtime 的全局状态</b>（runtime 继续服务其它类型）。
     * 与关服的相同点（有意保持一致）：
     * <ol>
     *   <li>先给有状态的邮箱投递一次 passivation（此时绑定已注销 / closing，新提交会失败，
     *       因此队列只会变空、不会再增长 —— 这是「卸载能收敛」的前提）；</li>
     *   <li>等待邮箱空闲与 passivation 完成，超时后停止（不无限等）；</li>
     *   <li>摘除时<b>生命周期策略不参与判定</b>，但「状态未保存成功」仍然会拒绝摘除 ——
     *       卸载不能成为丢数据的理由，剩下的邮箱会保留并记警告。</li>
     * </ol>
     */
    private int removeTargets(List<ActorMailbox> targets, long timeoutMs, String label) {
        if (targets.isEmpty()) {
            return 0;
        }
        List<ActorMailbox> pendingPassivation = new ArrayList<>();
        for (ActorMailbox mailbox : targets) {
            if (mailbox.mayHoldState()) {
                pendingPassivation.add(mailbox);
            }
        }
        requestPassivation(pendingPassivation);

        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(ActorRuntimeDefaults.MIN_GRACEFUL_SHUTDOWN_WAIT_MS, timeoutMs));
        int removed = 0;
        while (true) {
            removed += removeQuietMailboxes(targets);
            if (targets.isEmpty()) {
                break;
            }
            if (System.nanoTime() >= deadline) {
                ActorLog.defaultLog.warn(
                        "<ActorRuntime> mailbox removal incomplete, {}, remaining={}",
                        label, targets.size());
                break;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(ActorRuntimeDefaults.GRACEFUL_SHUTDOWN_POLL_MS));
            // 每轮补投：actor 可能在等待期间才建出来，或上次 passivation 失败后已过退避窗口。
            requestPassivation(pendingPassivation);
        }
        return removed;
    }

    /**
     * <b>危险动作</b>：丢弃某个 module 的全部邮箱。我明确它不要求"状态已保存" —— 未落库的状态会丢。
     * <p>
     * 用于调用方明确确认遗留状态可以不要的场景（见 {@code ActorManager#discardModuleMailboxes}）。
     * 仍然要求邮箱当前<b>不被占用</b>（不打断正在执行的消息），但会放弃在途的 passivation 结果：
     * 这是在"状态已无价值"的前提下做的取舍。
     */
    public int discardMailboxesOfModule(String module) {
        if (module == null || module.isBlank()) {
            return 0;
        }
        List<ActorMailbox> targets = withPrefix(module + ActorKey.SEPARATOR);
        int discarded = 0;
        for (ActorMailbox mailbox : targets) {
            if (mailbox.tryDiscard(m -> mailboxMap.remove(m.actorId(), m))) {
                host.dispatchActorDestroy(mailbox);
                discarded++;
            }
        }
        return discarded;
    }

    /**
     * 逐个尝试"强制摘除"（生命周期策略不参与）。我把摘除成功的从 {@code targets} 移除，好让外层按剩余量判断收敛。
     *
     * @return 本次成功摘除的数量
     */
    private int removeQuietMailboxes(List<ActorMailbox> targets) {
        int removed = 0;
        Iterator<ActorMailbox> iterator = targets.iterator();
        while (iterator.hasNext()) {
            ActorMailbox mailbox = iterator.next();
            if (host.tryRemoveMailbox(mailbox, System.currentTimeMillis(), true)) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    /**
     * 丢弃所有"关闭时可丢弃"的待处理消息。我把它放在关闭第一阶段：先丢可丢的，再排空必须消费的。
     */
    public void dropDiscardablePending() {
        for (ActorMailbox mailbox : mailboxMap.values()) {
            mailbox.dropDiscardablePending();
        }
    }

    /**
     * 给还有"必须消费"消息的邮箱补一次调度请求。我靠它在关闭时把在途消息推完。
     */
    public void requestDrainScan() {
        for (ActorMailbox mailbox : mailboxMap.values()) {
            if (mailbox.hasMustConsumePending()) {
                mailbox.requestSchedule();
            }
        }
    }

    /**
     * 是否还有"必须消费"的消息未完成。我把它作为关闭流程的收敛条件。
     */
    public boolean hasMustConsumePendingWork() {
        if (host.mustConsumeInFlight() > 0L) {
            return true;
        }
        for (ActorMailbox mailbox : mailboxMap.values()) {
            // 我用 isBusy() 而不是"队列非空"：这样能覆盖"已出队但还没登记计数"的窗口，
            // 否则关闭流程可能在某条必须消费的消息执行完成之前就收敛。
            if (mailbox.hasMustConsumePending() || mailbox.isBusy()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 关服补投名单里是否还有「尚未落库」的有状态邮箱。
     * <p>
     * 关服的收敛条件不能只看「有没有必须消费的消息」：一个有状态 actor 可能已经空闲、队列也空了，
     * 但它的 onPassivate 还没来得及执行（首轮投递时它在忙、随即空闲），此时必须继续等待，
     * 否则最后一行补投刚入队的 passivation 会被 {@code forceShutdown()} 直接 fail 掉，状态静默丢失。
     * <p>
     * 只看调用方持有的 {@code holders}（那是在关服开始时拍下的「可能持状态」名单），
     * 逐个读 {@link ActorMailbox#needsShutdownPassivation()}（不拿锁的快照判定）。
     */
    public boolean hasPendingShutdownPassivation(List<ActorMailbox> holders) {
        for (ActorMailbox mailbox : holders) {
            if (mailbox.needsShutdownPassivation()) {
                return true;
            }
        }
        return false;
    }
}
