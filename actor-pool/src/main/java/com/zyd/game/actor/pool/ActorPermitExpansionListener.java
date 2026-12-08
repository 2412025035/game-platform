package com.zyd.game.actor.pool;

/**
 * 额度扩容的<b>外部通知出口</b>。默认没有监听器（只有日志）；
 * 需要让 GM / 运维看到"什么时候扩过容"时，在本进程里注册一个实现即可。
 * <p>
 * <b>为什么要这个出口，而不是让 GM 去改额度</b>（2026-12-07 用户定）：
 * 扩容的依据是<b>运行观测</b>（{@code denied > 0}），GM 侧没有这份数据；若允许 GM 改额度，
 * 就会出现"人工值"与"自动值"两个写者互相覆盖，而且改动无法追溯到某次观测。
 * 所以联动方向只有一个：<b>actor 决定并执行扩容 → 把事实写出去 → GM 只读展示</b>。
 * <p>
 * <b>调用线程与代价（实现方必须知道）</b>：回调发生在 {@code ModulePermitReporter} 的
 * 周期线程上（默认 60 秒一次，非调度热路径），且<b>同步</b>调用。因此：
 * <ul>
 *   <li>实现里<b>不要</b>做长耗时阻塞（DB 写要走异步队列或批量落库），否则只会拖慢下一次上报；</li>
 *   <li>回调抛出的异常会被框架吞掉并降级成一条 WARN —— 通知失败绝不能让上报线程退出，
 *       但"通知一直在失败"必须能从日志里看出来。</li>
 * </ul>
 * <p>
 * <b>并发约定</b>：同一时刻只有一个上报线程调用它（{@code scheduleWithFixedDelay} 单线程），
 * 所以实现不需要为并发准备锁；但注册/注销可以由任意线程发生，见
 * {@link ActorRuntimeMonitor#setPermitExpansionListener(ActorPermitExpansionListener)}。
 */
@FunctionalInterface
public interface ActorPermitExpansionListener {

    /**
     * 一次扩容已经<b>生效</b>（额度已抬高，新许可可立即被使用）时回调。
     *
     * @param expansion 扩容前后的额度、档位与触发判据
     */
    void onPermitExpanded(ActorPermitExpansion expansion);
}
