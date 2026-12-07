package com.zyd.game.windowbench.tools;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMessage;

import java.util.HexFormat;

/**
 * 基准用的<b>"测试登录"</b>扩展：收到 {@link OwnEngineClaimProtocol#CMD} 的 CmdPb 请求后，
 * 把引擎签发的 UDP 认领凭证回给客户端。
 *
 * <h2>它在被测链路里的位置</h2>
 * {@code TCP → 帧切分 → CmdPbWithoutSeqMessageHandler → 会话 actor 邮箱 → 反序列化 →
 * CmdRequestDispatcher → 本方法 → server.completeLogin(session) → 凭证 hex → 响应写出}。
 * 也就是<b>真实业务登录</b>那条路：{@code completeLogin} 同时做两件事 —— 把会话置为已验证
 * （防线① 从此放行它）与签发一张绑到这条会话上的 UDP 凭证。
 *
 * <h2>为什么参数表最后一个是 {@link Session}（不是 SessionIdentifier）</h2>
 * 登录请求本身在<b>未验证</b>会话上到达：用 {@link com.zyd.game.engine.api.session.SessionIdentifier}
 * 会被防线① 拒掉（现象是"客户端登录一直超时"，服务端只有一条
 * {@code session must be validated} 的 WARN）。见 {@code ListenCmdPbRequest} 的签名表。
 *
 * <h2>为什么要自己把 {@link ServerContext} 存下来（{@code Extension.server} 是私有的）</h2>
 * {@code Extension} 里的 {@code server} 字段是 {@code private} 且没有访问器，而
 * {@code completeLogin} 恰恰<b>只</b>能在业务侧调用（它的定位就是"业务登录成功时上报"）。
 * 所以本类覆写 {@code setServerContext}（它是 {@code public}）把上下文留下来 ——
 * 这是目前唯一不需要改契约层的取法。{@code ListenCmdPbRequest} 的 javadoc 示例写的是
 * {@code server.completeLogin(session)}，那个 {@code server} 指的就是这里存下来的这一个。
 *
 * <h2>构造器签名由框架定死</h2>
 * {@code ExtensionManager.createExtensionInstance} 取的是 {@code (int id)} 构造器并
 * {@code setAccessible(true)}，所以本类必须有它、且必须有 {@code init()/destroy()}
 * （{@link Extension} 是抽象类）。
 *
 * <h2>并发约定</h2>
 * 本方法在<b>会话 actor 的串行上下文</b>里执行（同一会话严格串行，不同会话并行）。
 * {@code serverContext} 只在 {@code setServerContext} 里写一次（启动期，单线程），之后只读。
 */
public class OwnEngineClaimExtension extends Extension {

    /** 启动期由 {@code setServerContext} 注入；之后只读。 */
    private ServerContext serverContext;

    /**
     * @param id 扩展 id，由 {@code extension.yaml} 提供（本基准用 1）
     */
    public OwnEngineClaimExtension(int id) {
        super(id);
    }

    @Override
    public void setServerContext(ServerContext server) {
        // 必须先存再交给父类：父类的实现会登记监听方法，之后它们就可能被调用了。
        this.serverContext = server;
        super.setServerContext(server);
    }

    @Override
    public void init() {
    }

    @Override
    public void destroy() {
    }

    /**
     * 处理一条"测试登录"请求：上报登录成功并把 UDP 认领凭证回给客户端。
     * <p>
     * <b>{@code completeLogin} 返回 {@code null} 是合法的</b>：引擎没配 UDP 端点时不签发凭证
     * （业务代码不必到处判断"配了没配"）。这里把它变成<b>空字符串</b>回给客户端 ——
     * 客户端看到空凭证就是"这台服务器不提供 UDP 通道"，而不是"登录失败"。
     * <p>
     * <b>为什么凭证编成 hex</b>：见 {@link OwnEngineClaimProtocol} 的类注释 ——
     * 客户端要把它原样写入 22 字节的认领帧，hex 是双射且不依赖字节数组的读法。
     *
     * @param cmd     命令号（由分发器传入，等于 {@link OwnEngineClaimProtocol#CMD}）
     * @param request 已反序列化的请求（字段 {@code value} 无用，只让包体非空）
     * @param session 发起请求的会话（<b>这条</b>就是被"登录"的可靠通道会话）
     */
    @ListenCmdPbRequest(OwnEngineClaimProtocol.CMD)
    public void onTestLogin(String cmd, Message request, Session session) {
        byte[] ticket = serverContext.completeLogin(session);
        String hex = ticket == null ? "" : HexFormat.of().formatHex(ticket);

        ProtobufMessage response = ProtobufMessage.create(OwnEngineClaimProtocol.RESPONSE_CLASS);
        response.putString(OwnEngineClaimProtocol.FIELD_TICKET, hex);
        sendCmdPbResponse(cmd, response, session);
    }
}
