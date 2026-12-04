/**
 * 协议层（自有）：描述符池、cmd 映射池、动态 protobuf 消息与 JSON 载荷。
 *
 * <p>
 * <b>模块名为什么是 {@code protobuf-support} 而不是 {@code proto}（2026-10-27 改名）</b>：
 * 原名与两样东西混淆 —— ① 它听起来像"放 {@code .proto} 源文件的地方"，而本模块
 * <b>一个 {@code .proto} 都没有</b>（读的是构建产物 {@code .ds} 与 {@code proto_mapping.xml}）；
 * ② 它与发行包里的 <b>{@code proto/} 资源目录</b>同名，而那个是<b>数据</b>、这个是<b>代码</b>。
 * 详见 {@code com.zyd.game.protobuf.support} 的 package-info。
 *
 * <h2>在模块图中的位置</h2>
 * <pre>
 *   base-util   protobuf-support  ←  engine-api  ←  engine  ←  engine-demo / 业务服
 *               （本模块）                                    ←  windowbench
 * </pre>
 * 它不认识 engine，也不认识 actor：只认识 protobuf 运行时。
 * engine-api 对它是 {@code requires transitive}（{@code CmdPbRequest} 等公开签名里
 * 出现 {@link com.zyd.game.protobuf.support.ProtobufMessage}）。
 *
 * <h2>为什么它单独成模块，而不是并进 engine-api</h2>
 * windowbench 需要它但**不需要 engine**：压测端要按描述符编解码协议载荷，
 * 却不该被迫带上传输、会话与配置解析。这与 engine-api 从 engine 里拆出来的理由同源。
 *
 * <h2>三条使用边界</h2>
 * <ul>
 *   <li><b>两个池是进程级单例</b>：{@link com.zyd.game.protobuf.support.ProtobufDescriptorPool} 与
 *       {@link com.zyd.game.protobuf.support.ProtobufMappingPool} 都靠 {@code instance} 访问，
 *       且行为<b>不对称</b> —— 描述符池的每次 {@code loadFiles} 会<b>替换</b>整张表，
 *       映射池则<b>保留</b>旧条目。混用两份协议资源时，先加载的那份描述符会消失而映射还在；
 *       症状是"cmd 查得到类名、建消息却报 type not exist"。</li>
 *   <li><b>加载只在启动期</b>：两个池的 {@code loadFiles} 都是 {@code synchronized}，
 *       但读路径不加锁（靠 {@code volatile} 换引用）。热重载期间到达的请求可能读到旧表或新表，
 *       两者都自洽 —— 不允许出现"半张表"。</li>
 *   <li><b>不做帧头</b>：本模块只读写 protobuf 载荷。帧头（长度 / msgType / cmd 前缀 / 序号）
 *       在 engine-api 的 {@code CmdWireMode} 与 {@code CmdPayloadFormat} 里，改动那里才会动线格式。</li>
 * </ul>
 *
 * @see com.zyd.game.protobuf.support
 */
module com.zyd.game.protobuf.support {

    /**
     * protobuf 运行时：{@code ProtobufMessage.toDynamicMessage()} 的返回类型是
     * {@code DynamicMessage}、{@code ProtobufDescriptorPool.getDescriptor} 的返回类型是
     * {@code Descriptor}，两者都出现在本模块的公开签名里。
     * <p>
     * <b>这里刻意不写 transitive（2026-12-02 改）</b>：protobuf-java 4.36.2 是<b>自动模块</b>
     * （jar 里没有 {@code module-info.class}，只有 {@code Automatic-Module-Name}，
     * 实测 {@code jar --describe-module} 输出 {@code automatic}），而 {@code requires transitive}
     * 指向自动模块时 javac 必报 {@code requires transitive directive for an automatic module} ——
     * 这条告警在源码里消不掉，只能改写法或压掉。
     * <p>
     * 代价（使用者必须知道）：下游要自己写 {@code requires com.google.protobuf;}，才能在本模块
     * API 上使用 {@code DynamicMessage} / {@code Descriptor}。本工程内 engine-api / engine /
     * windowbench 都已各自声明；本工程外的新消费方同样要声明，漏了会在编译期得到
     * 「找不到符号: DynamicMessage」这类错误（不会静默）。
     * <p>
     * 为什么不用 {@code -Xlint:-requires-transitive-automatic} 压掉：那会把「自动模块的传递依赖
     * 不可知」这条提示对所有模块一起关掉，将来某个真正的传递依赖问题也会一起消失；改成非
     * transitive 是让源码与真实约束一致。
     */
    requires com.google.protobuf;

    /** {@code JsonFormat}（JSON 载荷）。只在本模块内部用，不外泄，所以不是 transitive。 */
    requires com.google.protobuf.util;

    /** 日志门面（描述符集解析失败）。本模块不绑具体实现，由运行方提供。 */
    requires org.slf4j;

    /** cmd 映射 XML 的解析（JDK 自带 DOM，不引第三方解析器）。 */
    requires java.xml;

    /** 唯一的对外包。没有 internal 子包：内部实现是包内可见的类，不需要再分一层。 */
    exports com.zyd.game.protobuf.support;
}
