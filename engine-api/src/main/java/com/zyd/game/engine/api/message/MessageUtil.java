package com.zyd.game.engine.api.message;

import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.TextFormat;

/**
 * Protobuf 消息工具类。我只提供"转成可读字符串"这类辅助，不参与线格式（线格式见 {@code CmdPayloadFormat}）。
 */
public class MessageUtil {
    public static String toProtufufJsonString(MessageOrBuilder message) {
        TextFormat.Printer printer = TextFormat.printer();
        return printer.escapingNonAscii(false).printToString(message).replaceAll("\n", ",");
    }
}