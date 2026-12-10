/**
 * 常量与键名登记处：配置键、Redis 键、DB 表/计数器键、属性键、结果码、时间口径。
 *
 * <p><b>定位</b>：全模块共用的字面量。这里的东西<b>不是</b>「随便放的常量」——
 * 大部分是<b>运行时契约</b>：配置文件里的键名、Redis 里的 key、库里的表名/计数器键。
 *
 * <p><b>依赖方向</b>（实测）：只依赖 {@code log}（个别类里打日志）。本包是叶子，谁都可以依赖它。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li><b>改名是静默失效</b>：改 {@code UserPropKey} 的枚举名、改配置键名、改 Redis 键前缀，
 *       编译期都不会报错；现象是「配置不生效」「缓存读不到」，而不是异常。
 *       改这些之前先 grep 配置文件与库里的存量键；</li>
 *   <li>{@code TimeScope} 是「每日刷新时间」的统一口径，服务器日不是自然日 —— 用它算跨天，
 *       不要直接 {@code new Date()} 取当天；</li>
 *   <li>{@code ResultConst} 家族（含 {@code UserResultConst}）的数值是<b>线上契约</b>（客户端按数值判分支），
 *       只增不改。</li>
 * </ul>
 */
package com.zyd.game.gameserver.constant;
