/**
 * Protobuf 扩展请求的注解与监听器：{@code ListenCmdPbRequest}（我给业务方法加的注解）与
 * {@code CmdPbRequestListener}（反射调用被注解的方法）。
 *
 * <p>
 * <b>使用方式</b>：在 {@code Extension} 子类的方法上标注 {@code @ListenCmdPbRequest("cmd")}，
 * 方法签名必须是 {@code (String, Message, SessionIdentifier)}；监听器会按 cmd 从
 * {@code ProtobufMappingPool} 查出消息类名并反序列化，再反射调用该方法。
 */
package com.zyd.game.engine.api.extension.request.pb;