/**
 * 底层引擎：传输、会话、配置、请求处理链路。
 *
 * <p>
 * <b>包名与契约字符串（2026-10-12 起分两轮改完）</b>：包名统一成 {@code engine.*}，
 * 与模块名 / artifactId / 文档口径一致；2026-10-27 又把最后一批旧前缀清掉 ——
 * 日志器名前缀（{@code EngineLogger.LOGGER_NAME_PREFIX}）与 4 个系统属性键
 * （{@code SystemPropertyKeys} 的值）现在是 {@code com.zyd.game.engine.*}。
 * <p>
 * <b>改它们的代价</b>：消费方的 log4j2/logback 配置与启动脚本按名字匹配，改了会静默失效
 * （日志落到 root、配置读不到回默认值）。所以全仓只有一份写法，且由
 * {@code PackageStructureTest.noSourceStillReferencesTheOldPackageName} 守着旧前缀不许回流 ——
 * 判据见 {@code game-platform/engine/copilot-instructions.md} §十四。
 *
 * <h2>requires 是怎么定的</h2>
 * 用 {@code jdeps --generate-module-info} 从<b>实际引用</b>推导，再人工确认：
 * 出现在本模块公开签名里的依赖写成 {@code requires transitive}（例如 actor 的类型会出现在
 * engine 的公开方法签名上），只在本模块内部用到的写成普通 {@code requires}。
 * 改依赖后应当重跑一次 jdeps，而不是手改。
 *
 * <h2>为什么这里没有 opens</h2>
 * 本模块的反射都发生在<b>模块内</b>（{@code MessageHandlerFactory} / {@code ExtensionManager}
 * 按配置里的类名实例化 handler / extension），同模块访问不受强封装限制。
 * 反过来，<b>别的模块</b>里被反射实例化的那些包要由被反射方自己 {@code opens} 给本模块 ——
 * 规则见 {@code engine/docs/05-pitfalls.md} §十二·二（原 {@code engine-demo} 的示例类已清理，
 * 它现在不再有 opens）。
 */
module com.zyd.game.engine {

    /** Actor 运行时；engine 的公开签名里出现 actor 类型，故 transitive。 */
    requires transitive com.zyd.game.actor;

    /**
     * 引擎契约层（消息模型与抽象、会话/传输/处理器抽象、扩展点、协议常量、事件总线、日志出口）。
     * <p>
     * <b>为什么是 transitive</b>：api 的类型出现在本模块的公开签名上
     * （{@code Session} / {@code MyByteBuffer} / {@code MessageTypes} / {@code Response} ...），
     * 消费方拿到本模块就必须同时读到那些类型，否则"用不了"。
     */
    requires transitive com.zyd.game.engine.api;

    /**
     * 协议层（自有，{@code com.zyd.game.protobuf.support}）：描述符池、cmd 映射池与 ProtobufMessage
     * 出现在本模块的公开签名上（{@code AbstractCmdPbRequest#getProtobufMessage} 等），故 transitive。
     * <p>
     * 它取代了原来的 {@code protobuf3.wrapper} + {@code message.api}（2026-10-26 删除：
     * 两者都没有声明许可证，且只发布在私有仓库）。
     */
    requires transitive com.zyd.game.protobuf.support;

    /**
     * protobuf 运行时：{@code MessageUtil} 直接用 {@code MessageOrBuilder} / {@code TextFormat}。
     * 不写 transitive 的理由与代价见 {@code com.zyd.game.protobuf.support} 的 module-info
     * （自动模块不能作为 transitive 目标而不告警，2026-12-02 改）。
     */
    requires com.google.protobuf;

    /** Netty：公开签名里出现 {@code ByteBuf}，故 transitive。 */
    requires transitive io.netty.buffer;
    requires transitive io.netty.common;
    requires transitive io.netty.transport;
    requires transitive io.netty.codec.http;
    requires io.netty.handler;
    requires io.netty.codec;
    requires io.netty.transport.classes.epoll;

    /** 日志门面。 */
    requires transitive org.slf4j;

    /** 通用库（配置/工具）。 */
    requires com.zyd.game.base.util;
    /*
      gson 的模块名是 com.google.gson 而不是 gson：gson 从 2.8.6 起自带 module-info.class，
      模块名由「按文件名推导」变成「显式声明」。protobuf 3.10.0 → 3.21.12 把传递的 gson
      从 2.8.5 带到 2.8.9，于是 `requires gson;` 会报「找不到模块: gson」
      （2026-11-02 实测，父 pom 已显式钉 2.8.9）。主代码直接用 JsonObject / JsonParser。
    */
    requires com.google.gson;
    requires java.management;
    requires org.dom4j;
    requires org.yaml.snakeyaml;

    /*
      导出面按"依赖方向"分组，从底往上排（下面的包不依赖上面的包）：
        config/core/transport.tls/util  —— 基础件与实现
        observer                          —— 扩展点实现
        message/session/transport         —— 协议与会话
        handler/extension                 —— 请求处理与扩展
        com.zyd.game.engine               —— 引擎门面（GameServerEngine / Version）
      注意：契约层（Command / LifecycleStage、异常、日志出口、事件总线、消息模型与抽象、
      会话抽象与事件、处理器抽象、扩展基类与注解、观察者接口、协议常量、字节缓冲）
      已经搬到 engine-api 模块，本模块不再导出它们 —— 消费方要那些类型请依赖 engine-api
      （本模块对它是 requires transitive，所以一般不必单独声明）。
      包级职责写在各自的 package-info.java 里；"哪个包该依赖哪个包"也在那里。
    */
    exports com.zyd.game.engine.util;
    exports com.zyd.game.engine.config;
    exports com.zyd.game.engine.core;

    exports com.zyd.game.engine.observer;

    exports com.zyd.game.engine.message.admin;
    exports com.zyd.game.engine.message.pingpong;
    exports com.zyd.game.engine.message.cmd;

    exports com.zyd.game.engine.session;
    exports com.zyd.game.engine.transport;
    exports com.zyd.game.engine.transport.tls;
    exports com.zyd.game.engine.transport.tcp;
    exports com.zyd.game.engine.transport.websocket;
    exports com.zyd.game.engine.transport.udp;
    exports com.zyd.game.engine.transport.kcp;
    exports com.zyd.game.engine.transport.compression;

    exports com.zyd.game.engine.handler;
    exports com.zyd.game.engine.handler.admin;
    exports com.zyd.game.engine.handler.pingpong;
    exports com.zyd.game.engine.handler.cmd;

    exports com.zyd.game.engine.extension;
    exports com.zyd.game.engine.extension.request;

    exports com.zyd.game.engine;
}
