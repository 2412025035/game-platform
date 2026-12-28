/**
 * 账号与用户的跨进程解析契约（{@code account.resolveOrCreate} / {@code user.resolveOrCreate}）。
 *
 * <h2>为什么在网关这一侧</h2>
 *
 * 登录网关需要对外的「渠道鉴权 → 选服」链路，但账号与用户属于分片库，写权限在
 * 游戏服（用户所有者）。网关只经本契约请求解析或创建，不直连库、不复制账户 DAO
 * （见 {@code archive/plans/done/login-gateway-plan.md} §6）。
 *
 * <h2>为什么两个契约分开</h2>
 *
 * 账号是跨区服的身份（{@code platform + thirdAccount → accountId}），用户是区服内的角色
 * （{@code accountId + zoneId → userId}）。它们的存储、唯一约束与所有者都不同，
 * 合成一个方法会让「账号已存在但该服还没角色」无法表达。
 *
 * <h2>幂等</h2>
 *
 * 两个方法都是幂等的：重复调用返回同一 id，只有首次 {@code created=true}。
 * 实现必须依赖存储的唯一索引，而不是内存判重。
 */
package com.zyd.game.rpc.account;
