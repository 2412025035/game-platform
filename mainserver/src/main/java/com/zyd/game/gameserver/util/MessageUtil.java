package com.zyd.game.gameserver.util;

import com.zyd.game.protobuf.support.Message;

/**
 * <b>消息构造的入口</b>：只提供「建一个空消息」，不在这里定义业务字段。
 *
 * <p><b>为什么只保留 {@code create()}</b>：本类曾经是一堆消息转换工具
 * （批量转列表、按字段塞值）的集合，那些方法已全部零引用。
 * 保留一个 {@code create()} 是让调用点不必直接依赖 {@code Message} 的具体工厂，
 * 将来换实现只改这一处。
 *
 * <p>字段怎么填由各业务自己的 {@code xxxResponses} 决定 —— 把「哪个命令带哪些字段」
 * 收进一个通用工具类，读写双方就都得靠记忆对齐，那不是工具层该承担的。
 */
public final class MessageUtil {

    private MessageUtil() {
    }

    public static Message create() {
        return Message.create();
    }
}