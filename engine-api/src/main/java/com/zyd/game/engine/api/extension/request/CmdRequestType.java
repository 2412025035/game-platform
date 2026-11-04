package com.zyd.game.engine.api.extension.request;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;

import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.extension.request.pb.CmdPbRequestListener;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.protobuf.support.Message;

/**
 * 扩展请求类型枚举：我把"协议格式"与"监听器怎么创建"绑在同一个枚举项上，避免两处各改一半。
 * <p>
 * 每一项我只关联三样东西，够运行时反射校验与创建监听器用：
 * <ul>
 *   <li>listenAnnoClass - 标注在业务方法上的注解类型（如 {@link ListenCmdPbRequest}）</li>
 *   <li>methodRequiredParameterTypes - 被注解方法的参数类型签名</li>
 *   <li>createCmdRequestListener - 工厂方法，创建对应的 {@link CmdRequestListener}</li>
 * </ul>
 * <p>
 * 目前我只接了 PROTOBUF；要加 JSON 就在这里加一项，运行时不需要改（它按枚举遍历）。
 *
 * @see CmdRequestListener
 */
public enum CmdRequestType {

	/** Protobuf 请求类型。方法签名我要求 (String cmd, Message msg, 会话参数)，最后一位决定要不要"已验证"。 */
	PROTOBUF(ListenCmdPbRequest.class, new Class<?>[] { String.class, Message.class, SessionIdentifier.class }) {
		@Override
		public CmdRequestListener createCmdRequestListener(Annotation anno, Object instance, Method method) throws Throwable {
			return new CmdPbRequestListener(listenAnnoClass, anno, instance, method);
		}
	},

	;

	public final Class<? extends Annotation> listenAnnoClass;
	public final Class<?>[] methodRequiredParameterTypes;

	private CmdRequestType(Class<? extends Annotation> listenAnnoClass, Class<?>[] methodRequiredParameterTypes) {
		this.listenAnnoClass = listenAnnoClass;
		this.methodRequiredParameterTypes = methodRequiredParameterTypes;
	}

	abstract public CmdRequestListener createCmdRequestListener(Annotation anno, Object instance, Method method) throws Throwable;

}