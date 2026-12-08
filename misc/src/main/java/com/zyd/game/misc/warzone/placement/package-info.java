/**
 * <b>物理承载分片</b>（Placement）：把每个逻辑战区（{@code groupIndex}）指派给一台跨服进程。
 *
 * <p><b>与 {@code com.zyd.game.misc.warzone} 的分工</b>（两层分片，缺一不可）：
 * <ul>
 *   <li>内层 {@code warzone}：回答「哪些服一起玩」—— 产出 {@code WarZoneSnapshot}；</li>
 *   <li>外层 {@code warzone.placement}：回答「这个逻辑战区由哪台跨服进程承载」——
 *       吃 {@code WarZoneSnapshot} + {@code PlacementPolicy} + 节点目录，产出
 *       {@code PlacementSnapshot}。</li>
 * </ul>
 * 两层都<b>只做纯计算</b>：不读系统时钟、不持有 DB / RPC / 日志对象。版本号与生效区间由持久化侧赋予。
 *
 * <p><b>为什么最小原子单位是「整个逻辑战区」</b>：一个逻辑战区内部的服共享同一份内存状态
 * （排行、房间、赛季进度）。把它拆到两台进程上，等于让两边各持一半状态 ——
 * 这不是「负载均衡」，是数据分裂。所以承载计算只有「整组指派」这一种动作，
 * 类型上不存在「拆组」的入口。
 *
 * <p><b>为什么地址不参与摘要</b>：{@code host:port} 与 {@code generation} 属于部署信息。
 * 把它们算进 {@code digest}，会让「换机器」看起来像「换了分片方案」，从而触发不必要的
 * 全量重新加载；而换机器本身只需要更新节点目录。
 *
 * <p><b>并发</b>：所有类型不可变；{@link com.zyd.game.misc.warzone.placement.ShardPlacementCalculator}
 * 无状态（只有静态方法），可被任意线程同时调用。
 */
package com.zyd.game.misc.warzone.placement;
