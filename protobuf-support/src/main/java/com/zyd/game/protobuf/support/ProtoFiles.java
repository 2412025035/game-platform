package com.zyd.game.protobuf.support;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.TextFormat;
import com.google.protobuf.util.JsonFormat;
import org.w3c.dom.Document;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * 协议资源的两件事：递归遍历目录、以及把消息打印成 JSON / 文本。
 *
 * <h2>打印配置是线格式的一部分（改之前必读）</h2>
 * {@link #toJsonString(MessageOrBuilder)} 的三项配置都参与字节结果：
 * <ul>
 *   <li>{@code printingEnumsAsInts()} —— 枚举打数字而不是名字。业务侧判断"结果码"时
 *       比的是数字；若改成名字，对端按数字读会得到 0（默认值），而且不报错；</li>
 *   <li>{@code omittingInsignificantWhitespace()} —— 去掉空白。JSON 载荷的长度字段
 *       按字节数算，多一个空格就让帧头与载荷对不上；</li>
 *   <li>{@code includingDefaultValueFields()} —— 连默认值一起打。业务侧常常依赖
 *       "字段一定在"来避免缺省分支；去掉它会让对端读到缺字段的消息。</li>
 * </ul>
 * 这三项与服务端、压测端共用同一份实现，所以只要都用本方法就不会分叉。
 *
 * <h2>为什么 JSON 是"先拼成 String 再写流"</h2>
 * {@link JsonFormat.Printer#print} 没有直接写 {@code OutputStream} 的重载，
 * 只能拿到 String。所以调用方若要长度，必须先序列化一次并留住结果 ——
 * 两次调用不保证逐字节相同（字段顺序由打印器决定）。
 *
 * <p>
 * 并发约定：全部静态无状态方法。{@link JsonFormat.Printer} 每次新建，不共享实例。
 */
final class ProtoFiles {

    private ProtoFiles() {
    }

    /**
     * 深度优先遍历文件（目录递归，遇到不存在直接返回）。
     *
     * <p>
     * 只遍历到"叶子文件"回调，目录本身不回调 —— 这样调用方不必自己判断
     * {@code file.isFile()}，少一处可能漏判的地方。
     */
    static void forEachFile(File file, Consumer<File> consumer) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] listFiles = file.listFiles();
            if (listFiles != null) {
                for (File subFile : listFiles) {
                    forEachFile(subFile, consumer);
                }
            }
        } else {
            consumer.accept(file);
        }
    }

    /**
     * 解析一份 XML。
     *
     * @throws ProtobufException 文件不存在、不是合法 XML、或解析器不可用
     */
    static Document loadXml(File file) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // 映射文件只由构建产物生成、不受外部输入影响，所以不做 XXE 加固；
            // 若将来允许加载用户提供的映射文件，这里必须关掉 DTD 与外部实体。
            DocumentBuilder builder = factory.newDocumentBuilder();
            return builder.parse(file);
        } catch (Throwable t) {
            // 消息里带上文件名与路径：这个异常几乎总是"路径配错/文件没生成"，
            // 只写"load xml error"会让人去查解析器。
            throw new ProtobufException("load xml error. fileName:" + file.getName()
                    + ", path:" + file.getAbsolutePath(), t);
        }
    }

    /**
     * protobuf JSON 形式（配置见类说明）。
     *
     * @throws ProtobufException 消息里有 JSON 表达不了的内容（例如未设置 required 字段）
     */
    static String toJsonString(MessageOrBuilder message) {
        try {
            return JsonFormat.printer()
                    .printingEnumsAsInts()
                    .omittingInsignificantWhitespace()
                    .includingDefaultValueFields()
                    .print(message);
        } catch (InvalidProtocolBufferException e) {
            throw new ProtobufException("把消息打印成 JSON 失败（message="
                    + message.getDescriptorForType().getFullName() + "）", e);
        }
    }

    /**
     * protobuf 文本形式（{@code TextFormat}），供日志使用。
     *
     * @param withNewLineCharacter {@code false} 时把换行替换成空格，让一条消息打在一行日志里
     */
    static String toText(boolean withNewLineCharacter, MessageOrBuilder message) {
        // TextFormat.Printer.printToString 不抛受检异常（protobuf 3.10.0 起）：
        // 出错时它抛 InvalidProtocolBufferException 的运行时包装是不存在的，
        // 所以这里不写 try/catch —— 写了会得到"异常从未被抛出"的编译错误。
        String text = TextFormat.printer().escapingNonAscii(false).printToString(message);
        return withNewLineCharacter ? text : text.replace('\n', ' ');
    }

    /** 把 JSON 形式写进输出流（UTF-8）。 */
    static void writeJson(MessageOrBuilder message, OutputStream output) throws IOException {
        output.write(toJsonString(message).getBytes(StandardCharsets.UTF_8));
    }
}
