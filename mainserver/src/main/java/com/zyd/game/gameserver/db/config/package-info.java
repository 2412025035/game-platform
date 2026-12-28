/**
 * 数据库<b>配置树</b>：把资源库的三张表读成 {@code DbGroupSpec → DbSpec → ConnPoolSpec}。
 *
 * <p><b>定位</b>：退出外部数据库访问层（{@code dbconnector}）的 S2 产物，对应外部的
 * {@code DbResource}。施工计划见 {@code archive/plans/done/dbconnector-exit-plan.md}。
 *
 * <p><b>依赖方向</b>（实测）：本包依赖 {@code db.conf}（优先级解析）、{@code db.crypto}（口令解密）、
 * {@code db}（建池前置校验）与 {@code data-support}（只读查询）；<b>不依赖任何外部构件类型</b> ——
 * 这是它能被单独验证的前提（对着真实资源库跑，不需要外部 {@code DbManager}）。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li>本包<b>只读不建</b>：不建连接池、不建 {@code Db}，也不改数据库；</li>
 *   <li>{@link com.zyd.game.gameserver.db.config.ConnPoolSpec#password()} 是<b>已解密</b>的明文，
 *       只交给建池层，不打印、不写日志；</li>
 *   <li>{@code dbGroupClassName} 与 {@code connPoolClassName} 是资源库里的<b>字符串</b>，
 *       本包原样读出（基线里是外部类名）；S4 时才决定是否映射成自有实现类；</li>
 *   <li>与外部实现的两处差异（单行失败直接抛、加载后跑 {@code DbMonitorPreflight}）写在
 *       {@code ResourceDbConfigLoader} 的类注释里。</li>
 * </ul>
 *
 * <p><b>并发</b>：加载器无状态；产物不可变。
 */
package com.zyd.game.gameserver.db.config;
