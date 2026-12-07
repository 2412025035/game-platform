/**
 * 引擎契约层：消息模型、会话/传输/处理器/扩展的抽象与协议常量。
 *
 * <h2>它在模块图中的位置</h2>
 * <pre>
 *   actor  ←  engine-api  ←  engine（运行时）  ←  engine-demo / 业务服
 *   （底层）    （契约，无运行时依赖）  （组合根 + 全部实现）
 * </pre>
 * 我刻意让本模块<b>不依赖</b> engine 运行时、也不依赖 actor：它只带"写一条消息 / 写一个扩展 /
 * 读一个会话"所需要的类型。
 *
 * <h2>我为什么要这一层（拆分判据）</h2>
 * 一个模块边界只有在能回答"独占依赖 / ≥2 个真实变化实例 / 独立发布或验证"时才值得存在。
 * 本模块满足的是第三条的变体：<b>它是唯一被"只想写业务扩展"的消费方需要的模块</b> ——
 * 业务方编译自己的扩展时不该被迫带上 Netty 传输、HTTP 编解码、YAML 配置解析。
 *
 * <h2>我用的边界判据（改本模块前必读）</h2>
 * 一个类能不能放进本模块，只看一条：<b>它是否引用引擎运行时</b>
 * （{@code GameServerEngine} / {@code SessionImpl} / {@code TransportManager} / {@code EngineConfig} ...）。
 * 引用了就不行。需要"服务器上下文"时用 {@code ServerContext} 接口（由运行时实现）。
 * <p>
 * 反例（都不是本模块该有的东西）：配置读取（要读文件）、会话实现（要 Netty Channel）、
 * 传输引擎（要 ServerBootstrap）、处理器工厂（要反射实例化具体处理器）。
 *
 * <h2>我是怎么定 requires 的</h2>
 * 出现在公开签名里的依赖写成 {@code requires transitive}：{@code MyByteBuffer} 与
 * {@code message.Response} 暴露 {@code ByteBuf}（netty-buffer，连带 netty-common）、
 * {@code EngineLogger} 暴露 slf4j 的 {@code Logger}。
 * <p>
 * protobuf 是唯一的例外（2026-12-02 改）：{@code MessageUtil} 的公开签名里确实有
 * {@code MessageOrBuilder} / {@code TextFormat}，但 protobuf-java 是<b>自动模块</b>，
 * {@code requires transitive} 指向它会让 javac 报
 * {@code requires transitive directive for an automatic module}，所以这里只写 {@code requires} ——
 * 消费方要用这些类型时必须自己声明 {@code requires com.google.protobuf;}。
 */
module com.zyd.game.engine.api {

        /** 字节缓冲与帧头（{@code MyByteBuffer} / {@code Response}）出现在公开签名里，所以我用 transitive。 */
    requires transitive io.netty.buffer;
    requires transitive io.netty.common;

        /** 日志出口：{@code EngineLogger} 的公开方法返回 slf4j 的 {@code Logger}，所以我用 transitive。 */
    requires transitive org.slf4j;

    /**
     * 消息工具直接用 protobuf 的 {@code MessageOrBuilder} / {@code TextFormat}，这些类型也出现在
     * 本模块的公开签名里。这里<b>不写</b> transitive：protobuf-java 是自动模块，
     * {@code requires transitive} 指向自动模块必报 {@code requires transitive directive for an automatic module}
     * （2026-12-02 改，理由与代价见 {@code com.zyd.game.protobuf.support} 的 module-info）。
     */
    requires com.google.protobuf;

    /**
     * 协议层（自有，{@code com.zyd.game.protobuf.support}）：{@code Message} 与 {@code ProtobufMessage}
     * 出现在 {@code ServerContext.sendCmdPbResponse}、{@code message.cmd.CmdPayloadFormat}、
     * {@code message.cmd.CmdPbRequest} 的公开签名里，所以是 transitive。
     * <p>
     * 它取代了原来的 {@code message.api} + {@code protobuf3.wrapper}（2026-10-26 删除：
     * 两者都没有声明许可证，且只发布在私有仓库）。
     */
    requires transitive com.zyd.game.protobuf.support;

    exports com.zyd.game.engine.api;
    exports com.zyd.game.engine.api.buffer;
    exports com.zyd.game.engine.api.constants;
    exports com.zyd.game.engine.api.core;
    exports com.zyd.game.engine.api.event;
    exports com.zyd.game.engine.api.exception;
    exports com.zyd.game.engine.api.extension;
    exports com.zyd.game.engine.api.extension.request;
    exports com.zyd.game.engine.api.extension.request.pb;
    exports com.zyd.game.engine.api.handler;
    exports com.zyd.game.engine.api.log;
    exports com.zyd.game.engine.api.message;
    exports com.zyd.game.engine.api.message.admin;
    exports com.zyd.game.engine.api.message.pingpong;
    exports com.zyd.game.engine.api.message.cmd;
    exports com.zyd.game.engine.api.metrics;
    exports com.zyd.game.engine.api.observer;
    exports com.zyd.game.engine.api.session;
}