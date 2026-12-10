/**
 * 资源库配置的<b>优先级解析</b>：{@code resourceconf} 一类表的「精确行优先、通配行兜底、按应用范围过滤」。
 *
 * <p><b>定位</b>：退出外部数据库访问层（{@code dbconnector}）的 S1 产物。
 * 外部实现把「读表 + 解析」写在一个类里；这里拆成两半：
 * {@link com.zyd.game.gameserver.db.conf.ScopedConf.ConfRow}（一行原始数据）+
 * {@link com.zyd.game.gameserver.db.conf.ScopedConf}（纯解析）。于是优先级规则可以脱离数据库单测。
 *
 * <p><b>依赖方向</b>（实测）：不依赖本模块任何包，也不依赖任何 JDBC 类型 —— 只用 JDK。
 * 这一层会在「基础设施第 1 段」被用到（那时日志链、配置链都还没起来）。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li>规则必须与外部实现<b>逐条一致</b>（拼接顺序、通配与空串等价、尾部通配裁剪、
 *       单值从具体到宽、整表从宽到具体）—— 抄错的表现是「读到别人的配置」，而配置本身看起来是对的；</li>
 *   <li>本包<b>不读表</b>：行由调用方读好再给（真实库读取在 S2 的配置树里做）；</li>
 *   <li>构造后不可变，可安全共享。</li>
 * </ul>
 */
package com.zyd.game.gameserver.db.conf;
