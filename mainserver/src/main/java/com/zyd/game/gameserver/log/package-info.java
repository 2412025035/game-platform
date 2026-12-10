/**
 * 日志：{@code MainLogger} 门面与异步写库的 writer 家族。
 *
 * <p><b>定位</b>：两条不同的东西放在一个包里 ——
 * {@code MainLogger} 是<b>排查线索</b>的出口（log4j2，异步 appender）；
 * {@code DbAsynWriter} / {@code ShardingDbWriter} 家族是<b>业务数据</b>的落库通道（按分片写库表）。
 * 两者的可靠性语义不同，别混着用。
 *
 * <p><b>依赖方向</b>（实测）：依赖 {@code config}（读日志/写库配置）；几乎所有包都依赖本包。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li><b>可丢 / 不可丢要写清</b>：异步写库的 writer 在队列满、关服、异常时会不会丢，
 *       取决于具体 writer 的实现与配置；新增 writer 时必须在类注释里写明「关服时能否丢、丢了谁负责补」；</li>
 *   <li>「给你看的结论」不要走这里：报告正文有自己的出口（见 {@code dev} 包的探针与压测工具的 {@code Report}），
 *       日志带时间/级别前缀，混在一起结论会读不出来；</li>
 *   <li>分片写库（{@code Sharding*}）的分片键与表名是<b>库结构契约</b>，改之前先确认部署侧的建表脚本。</li>
 * </ul>
 */
package com.zyd.game.gameserver.log;
