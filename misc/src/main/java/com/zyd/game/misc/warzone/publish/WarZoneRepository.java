package com.zyd.game.misc.warzone.publish;

import java.util.List;
import java.util.Optional;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneSnapshot;

/**
 * 已发布战区的<b>存储契约</b>（由各角色的组合根提供实现）。
 *
 * <p><b>为什么版本号在这里分配</b>：见 {@code package-info} —— JVM 计数器重启归零，
 * 会让「两个不同内容自称同一版本」。所以 {@link #append} 的实现必须在<b>存储事务内</b>
 * 分配版本号并做修订号比较。
 *
 * <p><b>为什么 {@link #append} 收 {@link PartitionPlan} 而不是 {@link WarZoneSnapshot}</b>：
 * 快照类型要求 {@code snapshotVersion > 0}，而版本号正是实现要分配的东西 ——
 * 收快照就得先造一个「版本号为 0 的快照」或干脆让调用方自己编版本，两条路都会把
 * 「版本由存储分配」这条不变量做废。收预览结果之后，实现调用
 * {@link WarZoneSnapshot#of} 拿到带版本与摘要的快照，摘要口径只有一处。
 *
 * <p><b>并发</b>：实现必须保证 {@link #append} 的「比较修订号 + 写入」是原子的
 * （数据库行锁 / 条件更新 / Redis Lua 均可）；本契约不提供 JVM 级锁，也<b>不要</b>在
 * 实现里用 {@code synchronized} 假装做到了 —— 那只约束单进程。
 */
public interface WarZoneRepository {

    /** 该用途的最新版本（不管是否已生效）；从未发布过返回空。 */
    Optional<WarZoneSnapshot> latest(String purpose);

    /** 指定版本；不存在返回空。 */
    Optional<WarZoneSnapshot> snapshot(String purpose, long snapshotVersion);

    /** 生效区间与 [fromMs, toMs) 有交集的版本（按版本升序）。 */
    List<WarZoneSnapshot> history(String purpose, long fromMs, long toMs);

    /** 当前修订号（用于乐观锁；从未发布过返回 0）。 */
    long currentRevision(String purpose);

    /**
     * 追加一个版本（<b>不可变</b>：已存在的版本不允许被覆盖）。
     *
     * <p><b>判定顺序是契约的一部分：先判幂等，再判乐观锁。</b>
     * <ol>
     *   <li>若<b>当前最新版本</b>的 {@code periodKey} 与 {@code digest} 与本请求完全一致 →
     *       返回 {@link PublishResult#idempotent}，<b>不写入</b>；</li>
     *   <li>否则若 {@code expectedRevision} 与存储不一致 → 返回 {@link PublishResult#conflict}，<b>不写入</b>；</li>
     *   <li>否则分配版本号并写入。</li>
     * </ol>
     *
     * <p><b>为什么幂等必须先判</b>（2026-11-03 由「响应丢失后重试」逼出来）：
     * 客户端提交成功后响应在网络上丢了，它不知道写没写，手里还是旧修订号。
     * 若先判修订号，重试会得到 {@code conflict}，客户端必须「重读修订号 → 再提交」才能成功 ——
     * 而这中间若又有人发布，它会一直冲突。先判幂等之后，同样的重试<b>一次</b>就返回
     * {@code idempotent} + 已分配的版本号，且绝不会产生第二个版本。
     *
     * <p>这条放宽是安全的：只有「当前最新版本内容与请求完全相同」才会命中幂等，
     * 那时重写一遍也只会得到同一个版本。内容不同时仍然走乐观锁。
     *
     * <p><b>{@code operator} 为什么是必填</b>：发布记录要能回答「是谁改的」（任务书 §8.4）。
     * 实现必须原样存下（不猜、不补默认值）——编一个来源比空着更糟，事后追责会指向一个不存在的人。
     * 自动周期发布用 {@code PeriodicPublisher.SYSTEM_OPERATOR}，人工发布用真实操作人。
     *
     * <p><b>「改了什么」不由调用方传</b>：差异摘要由<b>实现</b>在写入时算（它手里有上一版与新版），
     * 两处各算一次必然漂移 —— 而漂移的表现是「GM 页面看到的差异」与「记录里的差异」不一致。
     *
     * <p><b>什么时候必须 {@link PublishMode#FORCE}</b>：当前最新版本与请求的 {@code periodKey} 相同，
     * <b>或</b>新版本起点落在当前版本的生效窗口内。这两种情况都是在替换一份已经发布（可能已经生效）的
     * 权威内容 —— 用 {@link PublishMode#NORMAL} 时实现必须<b>拒绝</b>（{@link IllegalArgumentException}，
     * 消息要说明「需要显式 FORCE」），不能悄悄把当前这一期切成两段。
     *
     * @param purpose          用途
     * @param plan             预览结果（摘要与成员都来自它，实现不得重算或改写成员）
     * @param effectiveFromMs  生效起点（含）
     * @param effectiveToMs    生效终点（不含）；{@code -1} = 直到下一个版本
     * @param expectedRevision 调用方读到的修订号；内容相同则忽略它（见上），否则不一致时返回冲突
     * @param operator         操作来源（账号 / 工单号 / {@code system:periodic}）；空字符串表示「不知道」，
     *                         实现应原样存空而不是编造
     * @param mode             发布意图；{@code FORCE} 必须留痕（记录里能看出这是一次强改）
     * @return 结果（成功 / 冲突 / 幂等命中）
     */
    PublishResult append(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                         long expectedRevision, String operator, PublishMode mode);
}