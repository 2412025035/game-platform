/**
 * <b>合服单元租约控制面模型与仓储</b>（M1）：{@code game_unit_lease} 的唯一控制面写入口。
 *
 * <h2>写权划分</h2>
 * <ul>
 *   <li>控制面（{@link com.zyd.game.misc.warzone.lease.JdbcPlacementLeaseStore} /
 *       {@code control-plane} 模块 / ops-toolkit CLI）：{@code ACTIVE→DRAINING}、
 *       {@code FLUSHED→ACTIVE}（complete-handoff / rollback，epoch+1）、{@code force-handoff}、
 *       {@code import-static}；</li>
 *   <li>数据面（游戏服 {@code JdbcPlacementLeaseWriter}）：只允许 {@code DRAINING→FLUSHED}。</li>
 * </ul>
 *
 * <p><b>并发</b>：所有控制面写都是 {@code WHERE OwnerEpoch = expectedEpoch} 的条件更新，
 * 影响 0 行时回读当前行区分 {@code NOT_FOUND / EPOCH_CONFLICT / STATE_CONFLICT}。
 *
 * <p><b>零 DDL</b>：权威数据仍保存在资源库 {@code game_unit_lease}；审计流水落 JSONL 文件
 * （{@link com.zyd.game.misc.warzone.lease.FilePlacementAuditLog}）。
 */
package com.zyd.game.misc.warzone.lease;
