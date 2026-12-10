package com.zyd.game.gameserver.zone.placement;

/**
 * <b>归属快照的来源</b>：P0 是静态拓扑，P1 换成控制面（租约表 / 查询服务）。
 *
 * <p><b>约定</b>：
 * <ul>
 *   <li>{@link #load()} <b>不能返回 {@code null}</b>；没有数据就返回
 *       {@link PlacementSnapshot#empty(String, long)}；</li>
 *   <li>加载失败<b>要抛</b>，由 {@link PlacementRuntime} 保留上一份快照并计数 ——
 *       在这里吞掉异常会让「控制面连不上」表现成「所有单元突然无主」。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现会被刷新线程调用；若实现持有可变状态，必须自己保证线程安全。
 */
public interface PlacementSource {

    /**
     * 加载一份新快照。
     *
     * @return 非空快照
     * @throws RuntimeException 加载失败（调用方保留上一份并计数）
     */
    PlacementSnapshot load();

    /** 来源名（进快照与观测输出，例如 {@code static}）。 */
    String name();
}
