/**
 * 数据库<b>选库</b>：给定库组与分片键，选出库别名（{@code SingleDbGroup} / {@code IdSingleDbGroup} /
 * {@code IdSegmentHashDbGroup} 三种策略）。
 *
 * <p><b>定位</b>：退出外部数据库访问层（{@code dbconnector}）的 S3 第一片。选库是
 * 「数据写到哪个库」的唯一决定点 —— 这里错一位，表现是「某个玩家查不到数据」，
 * 而所有 SQL 都执行成功。所以它与外部实现做<b>逐 id 对照</b>（{@code DbSelectorParityTest}）。
 *
 * <p><b>依赖方向</b>（实测）：只依赖 {@code db.config} 的值对象与 JDK；<b>不建连接、不发 SQL</b>。
 * 建池与 {@code Db} 门面在 S3 的后续片里。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li>返回 {@code null} 是合法结果（id 合法但库没登记），调用方必须判空；</li>
 *   <li>配置键缺省值与外部实现一致（{@code segmentedStep=1000000}、{@code hashDivisor=10}、
 *       {@code availableIdRanges=0-0}）—— 改缺省值等于改历史数据的落库位置；</li>
 *   <li>本包无状态、纯函数；并发安全。</li>
 * </ul>
 */
package com.zyd.game.gameserver.db.group;
