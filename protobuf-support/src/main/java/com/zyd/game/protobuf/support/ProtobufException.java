package com.zyd.game.protobuf.support;

/**
 * 协议层的统一异常：描述符/映射加载失败、消息类型不存在、字段读写失败都抛它。
 *
 * <h2>为什么单独一个类型，而不是沿用 {@link RuntimeException}</h2>
 * 协议层的失败几乎都是<b>配置/资源</b>问题（描述符集没生成、映射 XML 里 cmd 写错、
 * 字段名与 proto 对不上），而不是业务逻辑错误。用一个专属类型，调用方才能一眼分开
 * 「协议资源配错了」与「业务代码有 bug」—— 这两者的处置完全不同：
 * 前者要去改构建产物或配置文件，后者要改代码。
 *
 * <p>
 * 它是<b>非受检</b>异常：协议层出现在每一条消息的收发路径上，若声明成受检异常，
 * 每个 handler 签名都得带上它，而那只会让人写 {@code catch (Exception e) {}} 把它吞掉。
 */
public class ProtobufException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * @param message 说明"哪一步、哪个名字"失败了（要能直接定位，不要只写"解析失败"）
     */
    public ProtobufException(String message) {
        super(message);
    }

    /**
     * @param message 说明"哪一步、哪个名字"失败了
     * @param cause   底层原因（protobuf 的解析异常、IOException 等）
     */
    public ProtobufException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * @param cause 底层原因；消息取 {@code cause.toString()}
     */
    public ProtobufException(Throwable cause) {
        super(cause);
    }
}
