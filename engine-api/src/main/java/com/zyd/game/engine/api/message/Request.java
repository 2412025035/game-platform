package com.zyd.game.engine.api.message;

/**
 * 请求消息抽象基类。我让所有上行消息都继承它，好让分帧层只认这一个类型。
 */
public abstract class Request {
	
	abstract public byte getMessageType();

}