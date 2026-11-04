package com.zyd.game.engine.api.extension.request.pb;

import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.SessionIdentifier;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标注在 Extension 方法上，声明它处理指定命令字的 Protobuf 请求。我把"要已验证"这条判据挂在方法签名上。
 *
 * <h2>两种合法签名，含义不同（2026-10-15 更正）</h2>
 * 方法参数是 {@code (String cmd, Message msg, 会话参数)}，而<b>我让最后一个参数的类型决定
 * 这条请求要不要"会话已验证"</b>（判据在 {@link CmdPbRequestListener} 的构造期，
 * <b>逐方法</b>判定，所以两种签名可以在同一个扩展里混用）：
 *
 * <table>
 *   <caption>两种合法签名与它们的含义</caption>
 *   <tr><th>方法的角色</th><th>最后一个参数</th><th>含义</th></tr>
 *   <tr><td><b>必须在"未验证状态"下被处理</b>的命令（<b>登录</b>）</td>
 *       <td>{@link Session}</td><td>不要求已验证</td></tr>
 *   <tr><td>其余业务命令</td><td>{@link SessionIdentifier}</td><td><b>要求已验证</b></td></tr>
 * </table>
 *
 * <p>
 * <b>我为什么要求登录方法必须用 {@link Session}</b>：登录请求本身在<b>未验证</b>会话上到达；
 * 若它用 {@link SessionIdentifier}，这条防线会把<b>登录请求自己</b>拒掉（现象是"客户端
 * 登录一直超时"，服务端只有一条 {@code session must be validated} 的 WARN）。
 * 登录处理方法里应当调 {@link com.zyd.game.engine.api.ServerContext#completeLogin}
 * 上报登录成功 —— 那会把会话置为已验证，之后的业务命令才走 {@link SessionIdentifier}。
 *
 * <p>
 * <b>我改过这段</b>：它此前写的是"必须符合签名：(String, Message, SessionIdentifier)"，那是错的
 * 它自己的示例用的就是 {@code Session}，而且按它写就登录不了。改成上面这张表。
 *
 * <p>
 * 使用示例：
 * <pre>
 * // 登录：用 Session，并在成功时上报（置已验证 + 拿 UDP 认领凭证）
 * &#64;ListenCmdPbRequest("login")
 * public void onLogin(String cmd, Message msg, Session session) {
 *     byte[] udpTicket = server.completeLogin(session);   // 没有 UDP 端点时返回 null
 *     // ... 把 udpTicket 放进登录响应
 * }
 *
 * // 业务：用 SessionIdentifier —— 未登录的会话到不了这里
 * &#64;ListenCmdPbRequest("hero.levelUp")
 * public void onHeroLevelUp(String cmd, Message msg, SessionIdentifier session) {
 *     // 处理英雄升级请求
 * }
 * </pre>
 *
 * @see CmdPbRequestListener
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ListenCmdPbRequest {

	/** 命令字。我用它做请求路由的 key，所以同一个扩展里不能有两个方法声明同一个值。 */
	public String value();

}