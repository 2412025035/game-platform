/**
 * 协议层：按 protobuf 描述符动态读写消息，外加 cmd 到消息类的映射表。
 *
 * <h2>为什么模块叫 {@code protobuf-support} 而不叫 {@code proto}（2026-10-27 改名）</h2>
 * 原名 {@code proto} 有两处歧义，而两处都会让人走错方向：
 * <ul>
 *   <li><b>它听起来像"放 {@code .proto} 源文件的地方"</b>，但本模块<b>一个 {@code .proto} 文件都没有</b> ——
 *       它读的是<b>构建产物</b>：{@code .ds}（FileDescriptorSet）与 {@code proto_mapping.xml}，
 *       而这两样东西由业务侧（例如游戏服）生成并放在<b>运行期的资源目录</b>里
 *       （引擎通过 {@code protoDescSetPath} / {@code protoMappingPath} 指向它们）；</li>
 *   <li><b>它和发行包里的 {@code proto/} 目录同名</b>：那个目录是<b>资源</b>
 *       （{@code proto/proto_desc_set/}、{@code proto/proto_mapping/}），
 *       而本模块是<b>代码</b>。同名的后果是读文档的人分不清"改这个目录"是在改代码还是改数据。</li>
 * </ul>
 * 改名后：{@code game-platform/protobuf-support} 是<b>代码</b>（protobuf 运行时封装），
 * 发行包里的 {@code proto/} 是<b>数据</b>（描述符与映射）。两处不再同名。
 *
 * <h2>这个包替换了什么</h2>
 * 它替换了外部的 {@code 旧协议库 protobuf3-wrapper} 与 {@code message-api}
 * （两者都没有声明许可证，且只发布在私有仓库 —— 外部开发者 clone 本仓库后无法构建）。
 * 替换的是<b>归属</b>，不是线格式：载荷仍是标准 protobuf 二进制或标准 protobuf JSON，
 * 帧头仍由 {@code engine-api} 的 {@code CmdWireMode} / {@code CmdPayloadFormat} 决定。
 *
 * <h2>四个类各自负责什么（读代码前先看这张分工）</h2>
 * <ul>
 *   <li>{@link com.zyd.game.protobuf.support.ProtobufDescriptorPool}：把 {@code .ds}（FileDescriptorSet）
 *       解析成可用的 {@code Descriptor}，按<b>全限定消息名</b>建索引；</li>
 *   <li>{@link com.zyd.game.protobuf.support.ProtobufMappingPool}：把 {@code proto_mapping.xml}
 *       解析成 {@code cmd → 消息类名} 的两张表（上行 / 下行）；</li>
 *   <li>{@link com.zyd.game.protobuf.support.ProtobufMessage}：一条按描述符读写的消息
 *       （只读 / 可写两个实现），字段名访问、序列化、JSON 打印都在这里；</li>
 *   <li>{@link com.zyd.game.protobuf.support.Message}：与协议无关的消息抽象（{@code putAll} / {@code entrySet}），
 *       让业务侧"填字段"的代码不必知道自己操作的是 protobuf。</li>
 * </ul>
 *
 * <h2>这个包不做什么（避免误用）</h2>
 * <ul>
 *   <li><b>不校验业务语义</b>：字段是否该有值、取值是否合法由 handler 决定；</li>
 *   <li><b>不做帧头</b>：长度前缀、msgType、cmd 前缀宽度、序号都在 engine-api；</li>
 *   <li><b>不缓存序列化结果</b>：可写消息每次改字段都会让快照失效，由
 *       {@code ReadWriteProtobufMessage} 内部按"脏标记"重建。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * 两个池是进程级单例：加载（{@code loadFiles}）用 {@code synchronized} 串行化，
 * 读路径通过 {@code volatile} 换整张表，所以读到的永远是某一次加载的完整结果，
 * 不会看到"半张表"。消息对象本身<b>不是</b>线程安全的（{@code DynamicMessage.Builder}
 * 有内部状态）—— 一条消息只应在一个线程里填字段，跨线程传递请先序列化。
 */
package com.zyd.game.protobuf.support;
