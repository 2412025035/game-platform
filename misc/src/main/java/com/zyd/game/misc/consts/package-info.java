/**
 * <b>游戏域公共常量</b>：配置键名、表达式构建器类型号、防沉迷口径。
 *
 * <p><b>为什么在 {@code misc} 而不是某个服的业务包</b>：这些值是<b>配置库与线上协议的一部分</b>，
 * 多个角色（游戏服 / 跨服 / GM / 离线作业）读同一份配置、用同一套口径。放在某一个服的包里，
 * 别的角色只能复制或反向依赖 —— 复制必然漂移，反向依赖会破坏依赖方向。
 *
 * <p><b>三个类分别对应三张"外部真相"</b>：
 * <ul>
 *   <li>{@link com.zyd.game.misc.consts.CommonConfigKeys}：数据库 {@code CommonConfig} 表里的键名。
 *       <b>大小写不统一是历史事实</b>（{@code IdCardValidatorURL} 与 {@code gameId} 混用），
 *       "按风格统一"等于让配置读不到；</li>
 *   <li>{@link com.zyd.game.misc.consts.ExprBuilderKeys}：配置表里 {@code exprBuilder} 的类型号；</li>
 *   <li>{@link com.zyd.game.misc.consts.AddictionConst}：防沉迷的时段与时长口径（政策相关，
 *       其中 {@code NAME_ENCRYPT_KEY} 与已存的加密姓名绑定，<b>不能随手轮换</b>）。</li>
 * </ul>
 *
 * <p><b>零第三方依赖</b>：只用 {@code java.base}，所以 {@code misc} 的"没有 {@code requires}"仍成立。
 *
 * <p><b>加新常量前先问三件事</b>：① 这个值是"外部真相"（配置库/协议/政策）还是内部约定？
 * 只有前者才放这里；② 能不能从借来构件里取真实值（反射调 getter）而不是手抄；
 * ③ 能不能写成可执行断言（比对用例 / 带库用例）—— 抄错这类值的表现都不是编译错误，
 * 而是"配了没生效""计数归零"这种静默故障。
 */
package com.zyd.game.misc.consts;
