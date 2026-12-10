package com.zyd.game.engine.transport;

import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMessage;

/**
 * 端到端 CmdPb 用例的<b>业务扩展</b>：收到 {@link CmdWireFixture#CMD} 的请求后回一条
 * {@code value + 1} 的响应。
 *
 * <p>
 * <b>它在被测链路里的位置</b>：
 * {@code TCP → Netty → 帧切分 → CmdPbWithoutSeqMessageHandler（MessageAsynHandler）→
 * SessionRequestLane.submit → 会话 actor 邮箱 → 反序列化 → CmdRequestDispatcher →
 * 本方法 → ProtobufMessage 序列化 → 响应写出}。
 * 也就是说"每条请求过一次泳道"在这里是<b>真的发生</b>的。
 *
 * <p>
 * <b>回 {@code +1} 而不是原样回显</b>：原样回显时，客户端把上一条的响应当成这一条的也看不出来
 * （同一连接上连发两条不同值就能分辨）。这与 windowbench 泳道测试样例的判据一致。
 *
 * <p>
 * <b>构造器签名由框架定死</b>：{@code ExtensionManager.createExtensionInstance} 取的是
 * {@code (int id)} 构造器并 {@code setAccessible(true)}，所以本类必须有它，并实现
 * {@code init()/destroy()}（{@link Extension} 是抽象类）。{@code server} 由基类
 * {@code setServerContext} 注入，所以 {@code sendCmdPbResponse} 不必自己找引擎。
 *
 * <p>
 * <b>参数表最后一个是 {@link Session}（不是 {@code SessionIdentifier}）</b>：
 * {@code CmdPbRequestListener} 的判据是"最后一个参数是不是 {@code Session}" —— 不是就要求会话
 * <b>已验证</b>（{@code isValidated()}），而验证要经过登录流程，用例不该为此引入登录依赖。
 * 用 {@code Session} 表示"这条消息不要求登录态"。
 *
 * <p>
 * <b>并发约定</b>：本方法在<b>会话 actor 的串行上下文</b>里执行（同一会话严格串行、不同会话并行），
 * 所以不持有可变字段、不做同步。
 */
public class CmdPbEndToEndExtension extends Extension {

    /**
     * @param id 扩展 id，由 {@code extension.yaml} 提供（本用例用 1）
     */
    public CmdPbEndToEndExtension(int id) {
        super(id);
    }

    @Override
    public void init() {
    }

    @Override
    public void destroy() {
    }

    /** 触发"大响应"的探针值（见 {@link #LARGE_RESPONSE_TEXT}）；其它值不受影响。 */
    public static final int COMPRESSION_PROBE_VALUE = 1000;

    /** 探针值对应的大段可压文本（512 字节 'z'）：用来让响应体足够大、压缩才看得出效果。 */
    public static final String LARGE_RESPONSE_TEXT = "z".repeat(512);

    /**
     * 处理一条 {@link CmdWireFixture#CMD} 请求：回 {@code value + 1}。
     *
     * <p>
     * <b>探针分支</b>（{@code value == COMPRESSION_PROBE_VALUE}）：额外把 {@code text} 填成 512 字节，
     * 让响应体足够大 —— 帧压缩的 S3（出站压缩）必须用大响应才观察得到，
     * 小响应按"压完更大就回落"的判据本来就该发明文。
     * 其它值（既有用例用的 7 / 41）行为不变，所以那些用例的逐字节断言仍然成立。
     *
     * @param cmd     命令字（由分发器传入，等于 {@link CmdWireFixture#CMD}）
     * @param request 已反序列化的请求（字段 {@code value}）
     * @param session 发起请求的会话
     */
    @ListenCmdPbRequest(CmdWireFixture.CMD)
    public void onRequest(String cmd, Message request, Session session) {
        int value = request.getInt(CmdWireFixture.FIELD_VALUE);
        ProtobufMessage response = ProtobufMessage.create(CmdWireFixture.RESPONSE_CLASS);
        response.putInt(CmdWireFixture.FIELD_VALUE, value + 1);
        if (value == COMPRESSION_PROBE_VALUE) {
            response.putString(CmdWireFixture.FIELD_TEXT, LARGE_RESPONSE_TEXT);
        }
        sendCmdPbResponse(cmd, response, session);
    }
}
