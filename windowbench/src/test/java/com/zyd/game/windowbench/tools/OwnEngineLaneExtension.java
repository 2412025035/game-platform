package com.zyd.game.windowbench.tools;

import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.session.Session;

/**
 * 基准用的<b>泳道负载</b>扩展：收到 {@link OwnEngineLaneProtocol#CMD} 的 CmdPb 请求后回一条
 * {@code value + 1} 的响应。
 *
 * <h2>它在被测链路里的位置</h2>
 * {@code TCP → Netty → 帧切分 → CmdPbWithoutSeqMessageHandler（MessageAsynHandler）→
 * SessionRequestLane.submitCritical → 会话 actor 邮箱 → 反序列化 → CmdRequestDispatcher →
 * 本方法 → ProtobufMessage 序列化 → 响应写出}。
 * 也就是说"每条请求过一次泳道"这件事在这里是<b>真的发生</b>的，而不是被绕过。
 *
 * <h2>为什么参数表最后一个是 {@link Session}（不是 SessionIdentifier）</h2>
 * {@code CmdPbRequestListener} 的判据是"最后一个参数是不是 {@code Session}"：不是就要求会话
 * <b>已验证</b>（{@code isValidated()}），而验证要经过登录流程 —— 基准不该为此引入登录依赖。
 * 用 {@code Session} 表示"这条消息不要求登录态"，这也正是心跳/预登录类消息的写法。
 *
 * <h2>构造器签名由框架定死</h2>
 * {@code ExtensionManager.createExtensionInstance} 取的是 {@code (int id)} 构造器并
 * {@code setAccessible(true)}，所以本类必须有它、且必须有 {@code init()/destroy()}
 * （{@link Extension} 是抽象类）。{@code server} 由基类 {@code setServerContext} 注入，
 * 因此 {@code sendCmdPbResponse} 不需要自己找引擎。
 *
 * <h2>并发约定</h2>
 * 本方法在<b>会话 actor 的串行上下文</b>里执行（同一会话严格串行，不同会话并行），
 * 所以这里不持有可变字段、也不做任何同步 —— 无状态是实现"可并行"的前提。
 */
public class OwnEngineLaneExtension extends Extension {

    /**
     * @param id 扩展 id，由 {@code extension.yaml} 提供（本基准用 1）
     */
    public OwnEngineLaneExtension(int id) {
        super(id);
    }

    @Override
    public void init() {
    }

    @Override
    public void destroy() {
    }

    /**
     * 处理一条泳道基准请求：回 {@code value + 1}。
     * <p>
     * 回显 {@code +1}（而不是原样回显或回常量）是为了让压测端能断言"响应确实是<b>针对这一条请求</b>
     * 生成的"：原样回显时，客户端把上一条的响应当成这一条的也看不出来。
     *
     * @param cmd     命令号（由分发器传入，等于 {@link OwnEngineLaneProtocol#CMD}）
     * @param request 已反序列化的请求（字段 {@code value}）
     * @param session 发起请求的会话
     */
    @ListenCmdPbRequest(OwnEngineLaneProtocol.CMD)
    public void onLaneBenchmarkRequest(String cmd, Message request, Session session) {
        ProtobufMessage response = ProtobufMessage.create(OwnEngineLaneProtocol.RESPONSE_CLASS);
        response.putInt(OwnEngineLaneProtocol.FIELD_VALUE,
                request.getInt(OwnEngineLaneProtocol.FIELD_VALUE) + 1);
        sendCmdPbResponse(cmd, response, session);
    }
}
