/**
 * <b>内容表装载的通用框架</b>：把导表工具（Luban）生成的强类型表装进各领域 catalog。
 *
 * <h2>职责：只做通用机制，不认识具体业务</h2>
 * 本包提供的是「定位产物、校验清单、跑业务规则、逐个安装」的通用能力：
 * <ul>
 *   <li>{@code ConfigTablesInitial}：启动链的一步，也提供 {@code reload(Path)} 供热更换快照；</li>
 *   <li>{@code ConfigTableProvider}：各领域登记「我有哪些表、怎么校验、装到哪」。</li>
 * </ul>
 * 哈希与清单的实现在 {@code com.zyd.game.config.runtime}，这里不重复实现。
 *
 * <h2>为什么具体表不在这里</h2>
 * 「配置装载」是通用能力，而「读什么表、怎么校验、接成哪个 Catalog」是领域的事。
 * 例如物品定义（{@code currency} / {@code stuff}）在物品模块里声明与映射。
 * 把物品表写死在公共装载器里，会让公共代码知道物品 —— 加一个领域就要改公共代码。
 *
 * <h2>默认关闭，配了就必须成功</h2>
 * 不设 {@code com.zyd.game.configDir} 时本包什么都不做：已有部署件里没有这些产物，
 * 强制要求会让升级即启动失败。设了之后，目录不存在、清单缺失、哈希不符、缺表、
 * 业务规则不过，一律启动失败并指名位置。
 *
 * <p>旧的 {@code com.zyd.game.jsonlConfigDir} 仍被接受（迁移期兼容），新名优先。
 */
package com.zyd.game.gameserver.config.tables;
