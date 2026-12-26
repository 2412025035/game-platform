/**
 * 裸引擎入口与部署自检工具模块（{@code RunEngine} / {@code CheckPlatform}、
 * 指标样例与业务接线示例，以及联调客户端与离线小工具）。
 *
 * <h2>关于 opens</h2>
 * 引擎按配置里的类名<b>反射实例化</b> handler / extension
 * （{@code MessageHandlerFactory} / {@code ExtensionManager}，用
 * {@code Class.forName} + {@code Constructor.setAccessible(true)}）。
 * 在 classpath 上跑（非模块路径）没有强封装限制；一旦放到模块路径上，
 * <b>被反射方自身</b>必须把相应包 {@code opens} 给 {@code com.zyd.game.engine}，
 * 否则运行期会抛 {@code InaccessibleObjectException}。
 * 本模块原有的示例 handler / extension 类已于 2026-12 清理，因此这里<b>不再有 opens</b>；
 * 若将来在新模块里按类名反射实例化非 public 类，仍须由那个模块自己声明 opens。
 *
 * <p>这条规则对反射构造契约的约束见 {@code engine/docs/06-backlog.md}。
 */
module com.zyd.game.engine.demo {

    /** 本模块与引擎的公开签名互相可见（{@code EngineMetrics} 等在公开类型中出现），所以 transitive。 */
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
    /**
     * {@code demo.metrics} 里的 {@code RateLoggingMetrics} 是给"接入方"照抄的样例，
     * 所以我把它 export 出去：它演示的是<b>引擎外部</b>怎么实现 {@code EngineMetrics}，
     * 如果连编译期都拿不到这个类型，样例就只能靠读源码传播。
     */
    exports com.zyd.game.engine.demo.metrics;
}
