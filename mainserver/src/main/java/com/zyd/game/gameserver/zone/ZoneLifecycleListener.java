package com.zyd.game.gameserver.zone;

import java.util.List;

import com.zyd.game.gameserver.zone.config.ZoneMergeRecord;
import com.zyd.game.gameserver.zone.config.ZoneMergeRecordDiff;

/**
 * <b>区服与合服单元的生命周期回调</b>（本模块唯一的监听器接口）。
 *
 * <p><b>为什么只有一个接口</b>：原先区服侧、单元侧、全局视图侧各有一套接口 + 一套空实现基类 +
 * 一套广播器（共 12 个类型），但本模块真正订阅的只有两件事 ——
 * 「单元就绪后起一个按开服天数变化的定时任务」与「记一下默认区服是哪个」。
 * 每个事件都拆一个接口，读代码的人必须先记住五套命名（{@code beforeGlobalZoneInit} /
 * {@code onGlobalZoneInit} / {@code onGlobalZoneResourceInit} / {@code afterAllGlobalZoneInit} …）
 * 才能回答「这个监听器到底在等哪个时点」，而答案往往只是「等服起来」。
 *
 * <p><b>全部是 {@code default} 空实现</b>：实现方只覆写关心的钩子，
 * 于是「空实现基类」这类适配器（{@code Simple*} 共 4 个）也一并消失。
 *
 * <p><b>时点语义</b>（按一轮加载/卸载的先后）：
 * <ul>
 *   <li>{@link #onUnitReady}：本轮<b>新建</b>的单元已挂上运行期对象、已进入索引，且它下面的区服
 *       也已经初始化完（回调在"本轮的区服全部就绪"之后发）—— 所以这里可以安全地读
 *       「该单元下最早的区服」来启动按开服天数巡检的任务；</li>
 *   <li>{@link #onZoneReady}：单个区服已挂上运行期对象并进入索引（可被 {@code getZone} 查到）；</li>
 *   <li>{@link #onUnitWillDestroy}：本轮<b>即将销毁</b>的单元，在销毁动作开始<b>之前</b>发一次；
 *       这是「停掉该单元定时任务」的唯一时点 —— 之后对象会被 close 并从索引摘掉；</li>
 *   <li>{@link #onZoneDestroyed}：单个区服已 close 并从索引摘掉；</li>
 *   <li>{@link #onMergeRecordsChanged}：合服记录<b>真的变化</b>时发（首次加载不发），
 *       活动模块据此决定「忽略 / 新开实例 / 延长」。</li>
 * </ul>
 *
 * <p><b>顺序</b>：就绪类（{@code onUnitReady} / {@code onZoneReady}）<b>正序</b>；
 * 销毁类（{@code onUnitWillDestroy} / {@code onZoneDestroyed}）<b>逆序</b> ——
 * A 依赖 B 时，先销毁 B 会让 A 在销毁里碰到已释放的资源。
 *
 * <p><b>异常</b>：广播方（{@link ListenerNotifier}）逐个 {@code catch Throwable} 并打 ERROR，
 * 一个监听器抛异常（含 {@code Error}）不会让其它监听器失联，也不会让本轮加载失败。
 * 实现方不需要自己兜异常，但要知道「你的异常会被记录后吞掉」。
 *
 * <p><b>并发</b>：回调发生在区服加载线程（持有更新锁）上，实现应<b>快速返回</b>；
 * 需要重活请自己转投线程池，不要在这里阻塞整轮加载。
 */
public interface ZoneLifecycleListener {

    /** 单个区服已就绪（挂上运行期对象、进入索引）。 */
    default void onZoneReady(Zone zone) {
    }

    /** 单个区服已销毁并摘出索引。 */
    default void onZoneDestroyed(Zone zone) {
    }

    /** 本轮新建的合服单元已就绪（已挂运行期对象、已进入索引）。 */
    default void onUnitReady(ZoneResource unit) {
    }

    /** 本轮即将销毁该合服单元（销毁动作开始之前，对象仍在索引里）。 */
    default void onUnitWillDestroy(ZoneResource unit) {
    }

    /**
     * 合服记录发生变化。
     *
     * @param diff    变化结论（含受影响的合服单元 id）
     * @param records 本轮的合服记录快照（只读）
     */
    default void onMergeRecordsChanged(ZoneMergeRecordDiff diff, List<ZoneMergeRecord> records) {
    }
}
