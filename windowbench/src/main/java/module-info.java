/**
 * Actor 并发窗口容量基准与整服承载量压测工具（独立工具，不参与生产运行）。
 *
 * <h2>为什么 requires java.compiler</h2>
 * {@code load/AdapterLoader} 用 {@code ToolProvider.getSystemJavaCompiler()} <b>就地编译</b>
 * 适配器源码（{@code --adapterSource}）。JDK 9 起编译器不再是默认可见的模块，
 * 漏了这条会以 {@code NullPointerException}（拿到的 compiler 是 null）出现，
 * 而不是"找不到模块"，所以这里显式声明并留注释。
 *
 * <h2>opens 为什么没有</h2>
 * 本工具的反射目标是<b>外部的适配器类</b>（由 {@code --adapterClass} / {@code --adapterSource}
 * 指定，通常在 classpath 上，属 unnamed module —— 它默认开放），
 * 不反射本模块自己的非公开成员，所以不需要 {@code opens}。
 *
 * <h2>测试与模块路径</h2>
 * 用例（JUnit 4，非模块化）在 <b>classpath</b> 上运行（见父 pom 的 surefire 配置），
 * 所以本描述符不参与用例执行；它由构建期的 javac 校验，并由
 * {@code jdeps --check} / {@code java --validate-modules} 单独验证。
 */
module com.zyd.game.windowbench {

    /** 被测量的对象：Actor 框架；公开签名里出现 actor 类型。 */
    requires transitive com.zyd.game.actor;

    /** 诊断日志：直接用 log4j2 API，不走 SLF4J 门面（理由见 pom）。 */
    requires transitive org.apache.logging.log4j;
    requires org.apache.logging.log4j.core;

    /** 与服务端通信的协议层（自有）：描述符池、cmd 映射池与动态消息。 */
    requires transitive com.zyd.game.protobuf.support;
    requires com.google.protobuf;

    /** 载体：WebSocket 客户端与替身服务端。{@code netty-handler} 提供 {@code wss} 的 {@code SslContext}。 */
    requires io.netty.buffer;
    requires io.netty.codec;
    requires io.netty.codec.http;
    requires io.netty.common;
    requires io.netty.handler;
    requires io.netty.transport;

    /** 读服务端配置里的加密口令（DES 解密，见 fleet/WorkspacePasswordCipher）。 */
    requires com.zyd.game.base.util;
    requires java.sql;

    /** 就地编译适配器源码（{@code ToolProvider.getSystemJavaCompiler()}）。 */
    requires java.compiler;

    /** 进程内观测量与 JMX 上报。 */
    requires java.management;
    requires jdk.management;

    /** 配置与脚本都是 XML（{@code DocumentBuilder}）。 */
    requires transitive java.xml;

    exports com.zyd.game.windowbench;
    exports com.zyd.game.windowbench.cli;
    exports com.zyd.game.windowbench.client;
    exports com.zyd.game.windowbench.discovery;
    exports com.zyd.game.windowbench.fleet;
    exports com.zyd.game.windowbench.fleet.cmd;
    exports com.zyd.game.windowbench.fleet.script;
    exports com.zyd.game.windowbench.fleet.sworn;
    exports com.zyd.game.windowbench.load;
    exports com.zyd.game.windowbench.scenario;
    exports com.zyd.game.windowbench.tools;
}
