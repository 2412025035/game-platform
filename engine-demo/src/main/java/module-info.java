/**
 * 引擎的示例模块（demo / benchmark 消息处理器与扩展）。
 *
 * <h2>为什么有 opens</h2>
 * 引擎按配置里的类名<b>反射实例化</b> handler / extension
 * （{@code MessageHandlerFactory} / {@code ExtensionManager}，用
 * {@code Class.forName} + {@code Constructor.setAccessible(true)}），
 * 而这些示例类里有 package-private 的（例如 {@code DemoMessageHandler}）。
 * 强封装下"跨模块 + 非公开类"的反射必须由<b>被反射方</b>显式打开，所以这里
 * 把这两个包 {@code opens} 给 {@code com.zyd.game.engine}。
 *
 * <p>在 classpath 上跑（非模块路径）时没有这层限制 —— 这条声明只在模块路径上生效，
 * 也就是把"引擎能反射进哪些包"从"隐式成立"变成了"显式声明"。
 * 我保留这条而不是省掉它，是因为示例模块一旦被当模块路径使用（引擎的 JPMS 化就是为了这个），
 * 缺 opens 的症状是运行期 {@code InaccessibleObjectException}，而那时离"少了一行声明"已经很远。
 */
module com.zyd.game.engine.demo {

    /** 示例类继承引擎的 handler / extension 基类，所以我必须 transitive：这些类型出现在本模块的公开签名里。 */
    requires transitive com.zyd.game.engine;

    /**
     * gson：{@code dev/SimpleWebSocketClient} 用 JsonObject 拼载荷。模块名是 {@code com.google.gson}
     * 而不是 {@code gson} —— gson 从 2.8.6 起自带 module-info.class（2026-11-02 实测，
     * protobuf 升级把传递的 gson 从 2.8.5 带到 2.8.9 时踩到「找不到模块: gson」）。
     */
    requires transitive com.google.gson;
    requires transitive io.netty.buffer;
    requires io.netty.codec.http;
    requires io.netty.common;
    requires io.netty.handler;
    requires io.netty.transport;
    /**
     * epoll 的 Java 类（{@code io.netty.channel.epoll.Epoll}，{@code CheckPlatform} 用它做部署自检）
     * 在 netty 4.2 里位于 {@code netty-transport-classes-epoll} 模块。
     * 4.1 时这条不需要显式声明（那个 jar 没有模块描述符、落在 classpath 上），
     * 4.2 起它是真模块，不写这条就报「包 io.netty.channel.epoll 在模块
     * io.netty.transport.classes.epoll 中可见，但本模块未读取它」。
     */
    requires io.netty.transport.classes.epoll;
    requires org.slf4j;

    exports com.zyd.game.engine.client;
    exports com.zyd.game.engine.client.admin;
    exports com.zyd.game.engine.client.admin.admin;
    exports com.zyd.game.engine.client.admin.websocket;
    exports com.zyd.game.engine.demo.actor;
exports com.zyd.game.engine.demo.extension;
    exports com.zyd.game.engine.demo.handler;
    /**
     * {@code demo.metrics} 里的 {@code RateLoggingMetrics} 是给"接入方"照抄的样例，
     * 所以我把它 export 出去：它演示的是<b>引擎外部</b>怎么实现 {@code EngineMetrics}，
     * 如果连编译期都拿不到这个类型，样例就只能靠读源码传播。
     */
    exports com.zyd.game.engine.demo.metrics;
    exports com.zyd.game.engine.message.benchmark;
    exports com.zyd.game.engine.message.demo;

    /** 引擎要反射实例化示例 handler（含 package-private 的 {@code DemoMessageHandler}），所以我 opens 给它。 */
    opens com.zyd.game.engine.demo.handler to com.zyd.game.engine;

    /** 同理：示例 extension 也由引擎反射创建，所以我 opens 给它。 */
    opens com.zyd.game.engine.demo.extension to com.zyd.game.engine;
}
