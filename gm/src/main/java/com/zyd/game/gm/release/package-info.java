/**
 * <b>服务端统一发布状态机</b>（M3 §3 / §4.4）。
 *
 * <h2>状态与允许的迁移</h2>
 * <pre>
 * PREPARE ──► CANARY ──► STEP(5%→25%→50%) ──► PROMOTE ──► DONE
 *    │          │              │                  │
 *    │          └──► ABORT ◄───┴──────────────────┘
 *    │                 │  （熔断 / 人工停扩量）
 *    └──► ROLLBACK ◄────┘  （按已发布单元逆序切回旧组）
 * </pre>
 *
 * <h2>接口与权限</h2>
 * 读（列表/详情/审计）要求 {@code GM_VIEWER}；所有推进、停止、回滚与紧急强切要求 {@code GM_OPERATOR}。
 * 操作员只取自认证会话，写操作全部追加 {@code release-audit.jsonl} 审计流水。
 *
 * <h2>默认关闭</h2>
 * {@code gm.release.enabled=false} 时控制器不注册（404）；开启后 {@code gm.release.root} 必填
 * （本地持久卷，保存 {@code releases.json} 与 {@code release-audit.jsonl}）。
 *
 * <h2>与控制面的边界</h2>
 * 本轮只落地状态机、持久化与审计；真正的排空/切主（M1 的 {@code game_unit_lease} 时序、
 * {@code JdbcShardLeaseStore} 的 digest 交接）与自动熔断（§4.3）尚未接入，
 * 状态机记录目标清单与逻辑代次，不伪造数据面已切换。
 */
package com.zyd.game.gm.release;
