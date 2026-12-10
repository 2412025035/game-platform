/**
 * 身份证相关的<b>本地能力</b>：格式校验、成年判定、实名核验（HTTP 第三方）。
 *
 * <p><b>为什么自成一个包</b>：这三件事都不属于「用户存储」或「登录编排」——
 * 格式校验是纯函数，实名核验是一次外部 HTTP 调用（可关闭、可替换服务商）。
 * 把它们放在一起，业务侧只依赖 {@link IdCardUtil} 与 {@link IdCardValidator} 两个类型。
 *
 * <p><b>依赖方向</b>：本包只依赖 JDK（{@code java.time} / {@code java.net.http}）与
 * {@code org.slf4j}；<b>不</b>依赖数据库、不依赖配置缓存 —— URL 与 appCode 由调用方
 * 以 {@code Supplier} 传进来（它们是运行期可变的配置，不能在建对象时求值）。
 *
 * <p><b>个人信息红线</b>：身份证号与姓名<b>不进日志</b>。异常与结果码可以记，
 * 号码本身不可以 —— 本包的日志一律只带结果码与失败原因。
 *
 * <p><b>并发</b>：{@link IdCardUtil} 全是静态纯函数；{@link HttpIdCardValidator}
 * 内部有同步的 LRU 缓存，可跨线程共享。
 */
package com.zyd.game.gameserver.user.idcard;
